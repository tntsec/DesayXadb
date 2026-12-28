package com.desay.xadb;

import android.content.Context;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 无线 ADB 开启：严格复刻德赛西威原版（com.example.xadb）的做法。
 *
 * <p>原版把下面的指令序列直接交给 {@code Runtime.exec} 执行，这里保持一致；
 * 仅额外补上了「真的在监听吗」的校验，避免属性写进去了但 adbd 没起 TCP。
 *
 * <p>开启：sys.usb.config none → service.adb.tcp.port 5555 → sys.usb.config adb
 * → 重启 adbd（有 root 用 stop/start，否则用 ctl.restart）
 * <br>关闭：ctl.restart adbd → service.adb.tcp.port -1 → ctl.restart adbd
 *
 * <p>注意：本类只走德赛这一条路，不再回退到安波福 FactoryUSB。
 */
final class AdbEnabler {
    /** 无线 ADB 默认端口。 */
    static final int ADB_PORT = 5555;
    /** 关闭时写入的值，adbd 见到非正数不会起 TCP 监听。 */
    private static final String PORT_OFF = "-1";
    /** adbd 重启后等待监听生效的上限。 */
    private static final long LISTEN_TIMEOUT_MS = 4000;
    /** 单次 loopback 探测的超时。 */
    private static final int SOCKET_TIMEOUT_MS = 800;

    static final class Result {
        final boolean ok;
        final String method;
        final String detail;
        final int port;
        /** TCP 监听探测结果：true=在听，false=没听，null=读不到 /proc 无法判断。 */
        final Boolean listening;

        Result(boolean ok, String method, String detail, int port, Boolean listening) {
            this.ok = ok;
            this.method = method;
            this.detail = detail;
            this.port = port;
            this.listening = listening;
        }
    }

    private AdbEnabler() {}

    /** 开启无线调试，返回最终结果（含真实监听状态）。 */
    static Result enable() {
        StringBuilder log = new StringBuilder();
        log.append("【德赛方式】开启无线 ADB\n");

        // 第 1 轮：与原版完全一致，普通身份执行。
        sequential(false, log);
        int port = currentPort();
        Boolean listening = waitListening();

        // 只有端口真的没写进去，才算权限不足 —— 这时才用 su 重跑同一套指令。
        // 端口写进去了、只是 adbd 还没起来，属于时序问题，提权重试没有意义，
        // 交给下面的 ctl 重试来处理。
        if (port != ADB_PORT) {
            log.append("\n端口未写入，改用 su 重试同一套指令…\n");
            sequential(true, log);
            port = currentPort();
            listening = waitListening();
        }

        // 仍没监听：再用 ctl.stop / ctl.start 直接驱动 init 重启一次 adbd。
        if (port == ADB_PORT && Boolean.FALSE.equals(listening)) {
            log.append("\n仍未监听，追加 ctl.stop / ctl.start adbd…\n");
            run("setprop ctl.stop adbd", log);
            sleep(400);
            run("setprop ctl.start adbd", log);
            listening = waitListening();
        }

        log.append("\nservice.adb.tcp.port = ").append(port == -1 ? "(读不到)" : port).append('\n');
        log.append("TCP ").append(ADB_PORT).append(" 监听 = ").append(describe(listening)).append('\n');

        // 以「adbd 真的在监听」为成功判据：车机上 app 进程读不到属性是常态，
        // 端口探测为 TRUE 就说明确实开了，属性只用于日志和端口号显示。
        boolean ok;
        if (Boolean.TRUE.equals(listening)) {
            ok = true;
        } else if (Boolean.FALSE.equals(listening)) {
            ok = false;
        } else {
            ok = port == ADB_PORT;
        }
        if (!ok) {
            log.append(Boolean.FALSE.equals(listening)
                    ? "adbd 未监听：重启被拒，或该机型不接受 service.adb.tcp.port。\n"
                    : "无法确认监听状态，且端口未写入：属性被 SELinux 拒绝，本机也没有可用的 su。\n");
        } else if (port != ADB_PORT) {
            log.append("注：属性对 app 不可读，但 adbd 已在 5555 监听，按成功处理。\n");
        }
        markEnabled(ok);
        return new Result(ok, ok ? "德赛 setprop" : "德赛 setprop（未生效）", log.toString(), port, listening);
    }

    /** 德赛原版的开机指令序列，逐条对齐；asRoot=true 时整条链路走 su。 */
    private static void sequential(boolean asRoot, StringBuilder log) {
        log.append(asRoot ? "（su）" : "（普通）").append("执行序列：\n");
        // 先复位 USB 配置，再写端口，再切回 adb —— 这一步会触发 init 让 adbd 带新端口重起。
        cmd("setprop sys.usb.config none", asRoot, log);
        cmd("setprop service.adb.tcp.port " + ADB_PORT, asRoot, log);
        cmd("setprop sys.usb.config adb", asRoot, log);
        if (asRoot) {
            // 原版的 stop / start 二进制（/system/bin/stop）会自检 uid，
            // 只有 root 才能过；有 root 时按原样执行。
            cmd("stop adbd", asRoot, log);
            cmd("start adbd", asRoot, log);
        } else {
            // 普通身份下 stop / start 必定返回 "Must be root"，
            // 改用等价的属性通道驱动 init 重启 adbd（原版关闭流程用的就是这条）。
            cmd("setprop ctl.restart adbd", asRoot, log);
        }
    }

    /** 关闭无线调试。 */
    static Result disable() {
        StringBuilder log = new StringBuilder();
        log.append("【德赛方式】关闭无线 ADB\n");

        // 与原版关闭按钮逐条对齐。
        close(false, log);
        int port = currentPort();
        if (port == ADB_PORT) {
            log.append("\n普通权限未生效，改用 su 重试同一套指令…\n");
            close(true, log);
            port = currentPort();
        }

        Boolean listening = waitNotListening();
        log.append("\nservice.adb.tcp.port = ").append(port == -1 ? "(读不到)" : port).append('\n');
        log.append("TCP ").append(ADB_PORT).append(" 监听 = ").append(describe(listening)).append('\n');

        // 关闭是否成功，同样以「端口不再监听」为准，不依赖属性可读性。
        boolean ok;
        if (Boolean.FALSE.equals(listening)) {
            ok = true;
        } else if (Boolean.TRUE.equals(listening)) {
            ok = false;
        } else {
            ok = port != ADB_PORT;
        }
        if (ok) {
            markEnabled(false);
        }
        return new Result(ok, ok ? "已关闭" : "关闭失败", log.toString(), port, listening);
    }

    /** 德赛原版关闭按钮的指令：重启 adbd → 端口置 -1 → 再重启。 */
    private static void close(boolean asRoot, StringBuilder log) {
        cmd("setprop ctl.restart adbd", asRoot, log);
        cmd("setprop service.adb.tcp.port " + PORT_OFF, asRoot, log);
        cmd("setprop ctl.restart adbd", asRoot, log);
    }

    /** 本次运行期间开启成功过。车机上 app 域读不到 service.adb.tcp.port，
     *  属性判定会假阴性，用这个标记兜住「刚开启就点功能」的场景。 */
    private static volatile boolean sessionEnabled;

    /** 开启/关闭成功后同步会话标记。 */
    static void markEnabled(boolean on) {
        sessionEnabled = on;
    }

    /** 当前是否已开启无线 ADB（用于界面重入时恢复状态）。 */
    static boolean isEnabled() {
        if (sessionEnabled) {
            return true;
        }
        Boolean listening = probeListening();
        if (Boolean.TRUE.equals(listening)) {
            return true;
        }
        if (Boolean.FALSE.equals(listening)) {
            return false;
        }
        return currentPort() == ADB_PORT;
    }

    /**
     * 在**后台线程**里做一次真实探测：能通过 adbd 执行命令，就说明通道可用。
     *
     * <p>为什么不直接用 {@link #isEnabled()}：主线程调它时 socket 探测会抛
     * NetworkOnMainThreadException（被吞成"无法判断"），只剩读属性一条路；
     * 而车机上 `service.adb.tcp.port` 对 app 域往往不可读，于是明明开着也判成没开。
     * 这里改成"真跑一条命令"，判据与实际要用的通道完全一致。
     */
    static boolean isUsable(Context c) {
        String out = AdbShell.exec(c, "echo desay-ready");
        if (out != null && !out.startsWith("无法以 shell 身份执行")) {
            sessionEnabled = true;
            return true;
        }
        sessionEnabled = false;
        return isEnabled();
    }

    /** 读取当前配置的无线 ADB 端口，未开启返回 -1。 */
    static int currentPort() {
        String v = SystemProps.get("service.adb.tcp.port", "");
        if (v == null || v.trim().isEmpty()) {
            v = Shell.exec("getprop service.adb.tcp.port");
        }
        return SystemProps.parseInt(v, -1);
    }

    /** 轮询等待 adbd 起监听，最多 LISTEN_TIMEOUT_MS。 */
    private static Boolean waitListening() {
        long deadline = System.currentTimeMillis() + LISTEN_TIMEOUT_MS;
        Boolean last = null;
        while (System.currentTimeMillis() < deadline) {
            last = probeListening();
            if (Boolean.TRUE.equals(last)) {
                return Boolean.TRUE;
            }
            if (last == null) {
                // 读不到 /proc，等下去也没意义。
                return null;
            }
            sleep(300);
        }
        return last;
    }

    /**
     * 轮询等待端口**不再监听**。
     *
     * <p>关闭流程最后一条是 {@code setprop ctl.restart adbd}，adbd 重启要几百毫秒；
     * 立刻探测往往还能连上，会把"已关闭"误判成失败。
     */
    private static Boolean waitNotListening() {
        long deadline = System.currentTimeMillis() + LISTEN_TIMEOUT_MS;
        Boolean last = null;
        while (System.currentTimeMillis() < deadline) {
            last = probeListening();
            if (Boolean.FALSE.equals(last)) {
                return Boolean.FALSE;
            }
            if (last == null) {
                return null;
            }
            sleep(300);
        }
        return last;
    }

    /**
     * 判断 adbd 是否真的在 TCP {@link #ADB_PORT} 上监听。
     *
     * <p>首选「连一下 127.0.0.1:5555」——应用有 INTERNET 权限即可，不依赖 SELinux 放行。
     * 只有在 socket 探测拿不到确定结论时，才回退去读 /proc/net/tcp(6)
     * （该文件对 platform_app / untrusted_app 通常是拒绝的，宽松模式才读得到）。
     *
     * @return true=在听，false=没听，null=无法判断
     */
    private static Boolean probeListening() {
        Boolean viaSocket = probeBySocket();
        if (viaSocket != null) {
            return viaSocket;
        }
        return probeByProc();
    }

    /** 连一下回环地址上的端口：连得上就是在听，拒绝连接就是没听。 */
    private static Boolean probeBySocket() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", ADB_PORT), SOCKET_TIMEOUT_MS);
            return Boolean.TRUE;
        } catch (ConnectException refused) {
            return Boolean.FALSE;
        } catch (Exception uncertain) {
            return null;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 回退方案：查 /proc/net/tcp(6) 里有没有 0A（LISTEN）状态的 5555。 */
    private static Boolean probeByProc() {
        boolean readable = false;
        for (String file : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader(file));
                readable = true;
                String line = r.readLine(); // 表头
                while ((line = r.readLine()) != null) {
                    if (isListenOnPort(line, ADB_PORT)) {
                        return Boolean.TRUE;
                    }
                }
            } catch (Exception ignored) {
                // 换下一个文件
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return readable ? Boolean.FALSE : null;
    }

    /** /proc/net/tcp 每行：sl local_address rem_address st ...，st=0A 即 LISTEN。 */
    private static boolean isListenOnPort(String line, int port) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 4) {
            return false;
        }
        String local = parts[1];
        String state = parts[3];
        int colon = local.lastIndexOf(':');
        if (colon < 0 || !"0A".equalsIgnoreCase(state)) {
            return false;
        }
        int p = SystemProps.parseInt(local.substring(colon + 1), -1);
        return p == port;
    }

    private static String describe(Boolean listening) {
        if (listening == null) {
            return "无法判断";
        }
        return listening ? "是" : "否";
    }

    private static void run(String cmd, StringBuilder log) {
        log.append(cmd).append(" -> ").append(Shell.exec(cmd)).append('\n');
    }

    /** 按身份执行一条 setprop / adbd 指令，并把输出记进日志。 */
    private static void cmd(String c, boolean asRoot, StringBuilder log) {
        String out = asRoot ? Shell.execAsRoot(c) : Shell.exec(c);
        log.append(c).append(" -> ").append(out).append('\n');
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
