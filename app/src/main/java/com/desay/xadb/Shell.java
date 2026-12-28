package com.desay.xadb;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

final class Shell {
    /** 单条命令的执行上限，避免 su 授权框没被点掉时把 HTTP 线程一直挂住。 */
    private static final long TIMEOUT_MS = 90_000;
    /** 探测 su 时的单项超时（su 管理器弹授权框时留点时间）。 */
    private static final long PROBE_TIMEOUT_MS = 6_000;

    /**
     * su 的候选路径，逐个显式尝试。
     *
     * <p>不能只靠 {@code Runtime.exec("su")}：Android 的 PATH 里 {@code /system/bin} 排在
     * {@code /system/xbin} 前面，而很多机型上只有后者才带 setuid 位
     * （实测某车机镜像：{@code /system/bin/su} 是 {@code -rwxr-xr-x}，
     * {@code /system/xbin/su} 是 {@code -rwsr-x---}）。挑错了就会静默 exit=1。
     */
    private static final String[] SU_CANDIDATES = {
            "su",
            "/system/xbin/su",
            "/system/sbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/magisk/.core/bin/su"
    };

    private static String suBinary;
    private static boolean suProbed;

    private Shell() {}

    static String exec(String command) {
        String r = run(new String[]{"sh", "-c", command}, TIMEOUT_MS);
        if (r != null) {
            return r;
        }
        return execAsRoot(command);
    }

    /**
     * 以 root 执行。先找到真正能拿到 uid=0 的 su（结果缓存），探测不到就返回可读的原因。
     */
    static String execAsRoot(String command) {
        String su = resolveSu();
        if (su == null) {
            return "su 不可用：没有找到能提权的 su"
                    + "（常见原因：/system/bin/su 未设 setuid；"
                    + "/system/xbin/su 权限是 -rwsr-x---，只允许 shell 组执行）";
        }
        String out = run(new String[]{su, "-c", command}, TIMEOUT_MS);
        if (out == null) {
            resetSuCache();
            return "su 执行失败: " + su;
        }
        return out;
    }

    /** 找到能返回 uid=0 的 su 二进制，结果缓存；找不到返回 null。 */
    private static synchronized String resolveSu() {
        if (suProbed) {
            return suBinary;
        }
        suProbed = true;
        for (String candidate : SU_CANDIDATES) {
            String out = run(new String[]{candidate, "-c", "id"}, PROBE_TIMEOUT_MS);
            if (out != null && out.contains("uid=0")) {
                suBinary = candidate;
                return suBinary;
            }
        }
        suBinary = null;
        return null;
    }

    /** 清了缓存，下次会重新探测（例如用户在 su 管理器里刚授过权）。 */
    static synchronized void resetSuCache() {
        suProbed = false;
        suBinary = null;
    }

    /**
     * 跑一条命令并读完 stdout + stderr。
     *
     * <p>stderr 必须并发抽走：{@code pm install} 这类命令会同时往两个流写，
     * 先读完 stdout 再读 stderr 会在管道缓冲区写满时死锁。
     *
     * @return 进程起不来（找不到二进制 / 无执行权限）时返回 null
     */
    private static String run(String[] cmd, long timeoutMs) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(cmd);
            return read(p, timeoutMs);
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static String read(Process p, long timeoutMs) throws Exception {
        final StringBuilder sb = new StringBuilder();
        final StringBuilder errSb = new StringBuilder();

        Thread drain = new Thread(() -> {
            try {
                BufferedReader err = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                String line;
                while ((line = err.readLine()) != null) {
                    synchronized (errSb) {
                        errSb.append(line).append('\n');
                    }
                }
            } catch (Exception ignored) {
            }
        }, "shell-stderr");
        drain.setDaemon(true);
        drain.start();

        BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String line;
        while ((line = out.readLine()) != null) {
            sb.append(line).append('\n');
        }

        boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        drain.join(800);
        synchronized (errSb) {
            sb.append(errSb);
        }
        if (done) {
            sb.append("exit=").append(p.exitValue());
        } else {
            p.destroy();
            sb.append("(超时 ").append(timeoutMs / 1000).append("s，已终止)");
        }
        return sb.toString().trim();
    }
}
