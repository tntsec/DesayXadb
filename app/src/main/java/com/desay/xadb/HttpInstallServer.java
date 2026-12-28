package com.desay.xadb;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 扫码安装用的极简 HTTP 服务：
 *   GET  /         上传页面
 *   GET  /result   最近一次安装结果（页面轮询用）
 *   GET  /health   探活
 *   POST /install  上传并安装 APK（multipart 或裸 body 都吃）
 */
final class HttpInstallServer extends Thread {
    static final int PORT = 8080;
    static final String ACTION_RESULT = "com.desay.xadb.INSTALL_RESULT";

    private static final String TAG = "DesayXadb";
    /** 收请求头的上限，客服端半开连接不会一直占着线程。 */
    private static final int HEADER_TIMEOUT_MS = 20_000;
    /**
     * 收请求体的单次读超时（不是总时长，数据在流动就会重置）。
     *
     * <p>没有这个超时，iOS 那边如果上传完成后连接没有正常收尾，
     * 服务端会一直阻塞在 read() 上 —— 表现就是手机上永远「安装中，请等待…」。
     */
    private static final int BODY_TIMEOUT_MS = 60_000;
    /** 允许的最大上传体积，防止异常请求把存储写满。 */
    private static final long MAX_BODY = 512L * 1024 * 1024;

    private static volatile String lastResult = "暂无安装记录";

    private final Context app;
    private volatile boolean running = true;
    private ServerSocket server;

    static void setLastResult(String r) {
        lastResult = r;
    }

    HttpInstallServer(Context context) {
        app = context.getApplicationContext();
        setName("desay-apk-http");
        setDaemon(true);
    }

    void shutdown() {
        running = false;
        try {
            if (server != null) {
                server.close();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void run() {
        try {
            server = new ServerSocket(PORT);
            lastResult = "服务已就绪，等待上传";
            while (running) {
                final Socket socket = server.accept();
                new Thread(() -> handle(socket)).start();
            }
        } catch (Exception ignored) {
        }
    }

    private void handle(Socket socket) {
        File tmp = null;
        try {
            socket.setSoTimeout(HEADER_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String header = readHeader(in);
            if (header == null) {
                return;
            }
            if (header.toLowerCase().contains("expect: 100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            String[] parts = header.split("\r\n")[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "";
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }

            if ("POST".equalsIgnoreCase(method) && path.startsWith("/install")) {
                // 先落一个「已收到」状态：万一响应回不去（iOS 上遇到过），
                // 上传页靠轮询 /result 仍然能知道服务端走到哪一步
                lastResult = "正在接收文件…";
                Log.i(TAG, "POST /install " + describeTransfer(header));

                socket.setSoTimeout(BODY_TIMEOUT_MS);
                tmp = receiveBody(in, header);
                Log.i(TAG, "请求体落盘 " + tmp.length() + " 字节");

                String boundary = findBoundary(header);
                File apk = boundary == null ? tmp : extractMultipart(tmp, boundary);
                String msg;
                if (apk == null) {
                    msg = "未解析到 APK 内容，请重新选择文件";
                } else if (!looksLikeApk(apk)) {
                    // 放宽 accept 之后（为了兼容 iOS）必须自己校验，别把选错的文件丢给 pm
                    msg = "上传的内容不是 APK，请选择 .apk 或 .apk.1 文件";
                } else {
                    Log.i(TAG, "解析出 APK " + apk.length() + " 字节，开始安装");
                    msg = installApk(apk);
                    if (apk != tmp) {
                        apk.delete();
                    }
                }
                Log.i(TAG, "安装结束：" + firstLine(msg));
                respond(out, 200, "text/plain; charset=utf-8", msg);
            } else if (path.startsWith("/result")) {
                respond(out, 200, "text/plain; charset=utf-8", lastResult);
            } else if (path.startsWith("/health")) {
                respond(out, 200, "text/plain; charset=utf-8", "ok");
            } else if (path.startsWith("/favicon")) {
                respond(out, 204, "text/plain; charset=utf-8", "");
            } else {
                respond(out, 200, "text/html; charset=utf-8", readAsset("web/index.html"));
            }
        } catch (Throwable e) {
            // 用 Throwable：大文件 OOM 时也要尽量回一句，别让手机端干等
            Log.e(TAG, "处理请求失败", e);
            lastResult = "安装失败：服务端异常 " + e;
            try {
                respond(socket.getOutputStream(), 500, "text/plain; charset=utf-8",
                        "服务异常: " + e);
            } catch (Exception ignored) {
            }
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 安装 ----------

    /**
     * 装包时用 {@code pm install -i} 指定的 installer 包名（车机应用商店）。
     * 系统会把这次安装记成「由该商店发起」，部分车机据此放行。
     */
    static final String INSTALLER_PACKAGE = "com.zone.hmi.appstore";

    /**
     * {@code pm install} 没成功时，是否退回「拉起系统安装器让用户点确认」。
     *
     * <p>默认 {@code false}：上传后只走 pm 命令，失败就把 pm 的原始输出回显给上传页，
     * 不做静默降级——否则会掩盖「本机没有 root / 没有 INSTALL_PACKAGES」这个事实。
     * 若某些车机确实只能手动确认，把它改成 {@code true} 即可。
     */
    private static final boolean FALLBACK_TO_INSTALLER = false;

    /**
     * 扫码上传后的安装，目标命令就是
     *
     * <pre>pm install --user 0 -i "com.zone.hmi.appstore" -r &lt;apk 绝对路径&gt;</pre>
     *
     * 等价于在电脑上跑 {@code adb shell pm install -i ... -r ...}。
     *
     * <p>为什么带 {@code --user 0}：不指定 user 时 {@code pm install} 按 {@code USER_ALL(-1)} 走，
     * 非 shell 身份会先撞上
     * {@code SecurityException: doCreateSession ... requires android.permission.INTERACT_ACROSS_USERS_FULL}，
     * 根本走不到安装那一步。显式指定当前用户 0 才绕开这个前置检查（车机基本都只有 user 0）。
     *
     * <p>为什么分四层：{@code pm install -i} 有<b>两道独立</b>的门——
     * ① 调用方要持有 {@code INSTALL_PACKAGES}；② {@code -i} 的包必须属于调用方 uid。
     * 第 ② 条只对 <b>root(0) / shell(2000)</b> 豁免（实测普通应用哪怕 platform 签名、
     * 甚至 system uid 都会被 {@code AppOpsManager.checkPackage} 拒掉）。
     * 所以能通过的身份只有三种，按「代价从小到大」依次尝试：
     *
     * <ol>
     *   <li><b>本机 adbd 的 shell 会话</b>：应用自己连 127.0.0.1:5555 走 ADB 协议，
     *       adbd 派生出的 shell 就是 uid 2000 —— 不需要 root，两条门全过。首选。</li>
     *   <li><b>su 提权到 root</b>：同样两条门全过，但要求固件里 su 真的能用。</li>
     *   <li><b>应用自身持有 INSTALL_PACKAGES</b>（priv-app / 系统应用）：能装，
     *       但 {@code -i} 仍可能因归属不符被拒。</li>
     *   <li>同上的<b>无 {@code -i}</b> 版本：装得上，只是 installer 记为本应用。</li>
     * </ol>
     */
    private String installApk(File apk) {
        final String path = apk.getAbsolutePath();
        final String withInstaller = "pm install --user 0 -i \"" + INSTALLER_PACKAGE + "\" -r \""
                + path + "\"";
        final String plain = "pm install --user 0 -r \"" + path + "\"";
        lastResult = "正在安装…";

        StringBuilder trace = new StringBuilder();
        String shellDiag;

        // 1) 本机 adbd：应用自己连本机 5555，拿 shell(uid 2000) 身份执行。
        //    必须先把 APK 暂存到 shell/system 都能读的位置——应用私有目录是 0700，
        //    system_server 替我们打开文件时会直接 EACCES。
        final String remote = "/data/local/tmp/desay_" + System.currentTimeMillis() + ".apk";
        final String shellCmd = "pm install --user 0 -i \"" + INSTALLER_PACKAGE + "\" -r \""
                + remote + "\"";
        String stageErr = AdbShell.push(app, apk, remote, new AdbShell.Progress() {
            private long lastStep = -1;

            @Override
            public void onProgress(long done, long total) {
                // 每 2MB 刷一次状态即可，太频繁会让轮询一直变
                long step = done / (2 * 1024 * 1024);
                if (step != lastStep) {
                    lastStep = step;
                    lastResult = String.format(java.util.Locale.US,
                            "正在传输 %.1f / %.1f MB", done / 1048576.0, total / 1048576.0);
                }
            }
        });
        if (stageErr == null) {
            lastResult = "正在安装…";
            String shellOut = AdbShell.exec(app, shellCmd);
            AdbShell.exec(app, "rm -f '" + remote + "'");
            if (isPmSuccess(shellOut)) {
                return done("安装成功（本机 adbd · shell）", shellCmd, shellOut);
            }
            shellDiag = shellOut;
            trace.append("【1 本机 adbd · shell】\n$ ").append(shellCmd)
                    .append('\n').append(shellOut).append('\n');
        } else {
            shellDiag = stageErr;
            trace.append("【1 本机 adbd · shell】不可用：").append(stageErr).append('\n');
            // 传输中途失败会在 /data/local/tmp 留下半截文件，顺手清掉
            AdbShell.exec(app, "rm -f '" + remote + "'");
        }

        // 2) su 提权到 root
        String rootOut = Shell.execAsRoot(withInstaller);
        if (isPmSuccess(rootOut)) {
            return done("安装成功（root）", withInstaller, rootOut);
        }
        trace.append("【2 root · su】\n$ ").append(withInstaller)
                .append('\n').append(rootOut).append('\n');

        // 3) / 4) 应用自身身份（只有持有 INSTALL_PACKAGES 才有意义）
        if (hasInstallPermission()) {
            String appOut = Shell.exec(withInstaller);
            if (isPmSuccess(appOut)) {
                return done("安装成功（应用身份）", withInstaller, appOut);
            }
            trace.append("【3 应用身份 · 带 -i】\n$ ").append(withInstaller)
                    .append('\n').append(appOut).append('\n');

            String plainOut = Shell.exec(plain);
            if (isPmSuccess(plainOut)) {
                return done("安装成功（应用身份，installer 记为本应用）", plain, plainOut);
            }
            trace.append("【4 应用身份 · 不带 -i】\n$ ").append(plain)
                    .append('\n').append(plainOut).append('\n');
        } else {
            trace.append("【3/4 应用身份】已跳过：本应用没有 INSTALL_PACKAGES")
                    .append("（非系统 / 非 priv-app），应用身份无法创建安装会话。\n");
        }

        StringBuilder msg = new StringBuilder("安装失败\n").append(trace).append("\n—— 诊断 ——\n");
        if (shellDiag.contains("无法以 shell 身份执行")) {
            msg.append("· 第 1 层不可用：").append(shellDiag.replace("无法以 shell 身份执行：", ""))
                    .append('\n');
        }
        if (trace.indexOf("does not belong to") >= 0) {
            msg.append("· -i ").append(INSTALLER_PACKAGE)
                    .append(" 被拒：installer 包必须属于调用方 uid，只有 root/shell 豁免。\n");
        }
        if (!hasInstallPermission()) {
            msg.append("· 本应用没有 INSTALL_PACKAGES，应用身份这条路走不通。\n");
        }
        msg.append("\n可行出路：① 让第 1 层通（本机 adbd 可连、且不要求人工授权）；")
                .append("② 用带可用 su 的固件；③ 把本应用放进 priv-app。");

        if (FALLBACK_TO_INSTALLER) {
            msg.append("\n已回退系统安装器：").append(installWithSystemUi(apk));
        }
        lastResult = msg.toString();
        return lastResult;
    }

    /** 成功时的统一上报格式：结论 + 实际执行的命令 + 原始输出。 */
    private static String done(String head, String cmd, String out) {
        String s = head + "\n$ " + cmd + "\n" + out;
        lastResult = s;
        return s;
    }

    /** pm 的成功标志：最后打印 Success，且没有 Failure。 */
    private static boolean isPmSuccess(String out) {
        return out != null && out.contains("Success") && !out.contains("Failure");
    }

    /** APK 是 zip 容器，前两字节必为 "PK"。用来挡住选错的文件（含 .apk.1 改名的真 APK）。 */
    private static boolean looksLikeApk(File f) {
        if (f == null || !f.isFile() || f.length() < 4) {
            return false;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            return in.read() == 'P' && in.read() == 'K';
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 是否持有静默安装权限。 */
    private boolean hasInstallPermission() {
        return app.checkCallingOrSelfPermission(android.Manifest.permission.INSTALL_PACKAGES)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** 兜底路径：经 ApkProvider 把文件交给系统安装器（仅在 FALLBACK_TO_INSTALLER 打开时使用）。 */
    private String installWithSystemUi(File apk) {
        try {
            File dir = ApkProvider.shareDir(app);
            File dst = new File(dir, "upload.apk");
            copy(apk, dst);

            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(ApkProvider.uriFor(dst.getName()),
                    "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            app.startActivity(i);

            return "已交给系统安装器，请在车机上点「安装」完成";
        } catch (Exception e) {
            return "调起系统安装器失败: " + e;
        }
    }

    /** 拷贝文件。 */
    private static void copy(File src, File dst) throws Exception {
        InputStream in = new FileInputStream(src);
        OutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 请求解析 ----------

    private static String readHeader(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = 0, c;
        while ((c = in.read()) != -1) {
            buf.write(c);
            if (prev == '\r' && c == '\n') {
                byte[] h = buf.toByteArray();
                if (h.length >= 4
                        && h[h.length - 4] == '\r' && h[h.length - 3] == '\n'
                        && h[h.length - 2] == '\r' && h[h.length - 1] == '\n') {
                    break;
                }
            }
            prev = c;
        }
        if (buf.size() == 0) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /**
     * 把请求体**流式**落到临时文件。
     *
     * <p>老实现是把整个 body 读进 byte[]，一个 100MB 的 APK 会同时产生
     * 两份以上完整副本，在车机上直接 OutOfMemoryError —— 那是 Error 不是 Exception，
     * 线程会静默死掉、HTTP 响应永远发不出去，手机端就一直停在「安装中」。
     */
    private File receiveBody(InputStream in, String header) throws Exception {
        File f = File.createTempFile("push", ".apk", app.getCacheDir());
        BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(f), 64 * 1024);
        try {
            String lower = header.toLowerCase();
            if (lower.contains("transfer-encoding:") && lower.contains("chunked")) {
                copyChunked(in, out);
            } else {
                long len = contentLength(header);
                if (len < 0) {
                    copyToEnd(in, out);
                } else if (len > MAX_BODY) {
                    throw new Exception("文件过大：" + len + " 字节");
                } else {
                    copyExactly(in, out, len);
                }
            }
        } finally {
            try {
                out.flush();
            } catch (Exception ignored) {
            }
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
        return f;
    }

    private static long copyChunked(InputStream in, OutputStream out) throws Exception {
        long total = 0;
        while (true) {
            String line = readLine(in);
            if (line == null) {
                break;
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            int size;
            try {
                size = Integer.parseInt(line.trim(), 16);
            } catch (Exception e) {
                throw new Exception("chunk 头非法: " + line);
            }
            if (size == 0) {
                readLine(in);
                break;
            }
            total += copyExactly(in, out, size);
            readLine(in);
            if (total > MAX_BODY) {
                throw new Exception("文件过大，已拒绝");
            }
        }
        return total;
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                buf.write(c);
            }
        }
        if (!any) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** 精确拷贝 n 字节；客户端提前断开时有啥算啥，不无限等。 */
    private static long copyExactly(InputStream in, OutputStream out, long n) throws Exception {
        byte[] buf = new byte[64 * 1024];
        long remain = n;
        while (remain > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, remain));
            if (r < 0) {
                break;
            }
            out.write(buf, 0, r);
            remain -= r;
        }
        return n - remain;
    }

    private static long copyToEnd(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
            if (total > MAX_BODY) {
                throw new Exception("文件过大，已拒绝");
            }
        }
        return total;
    }

    private static long contentLength(String header) {
        for (String line : header.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                try {
                    return Long.parseLong(line.substring(15).trim());
                } catch (Exception ignored) {
                }
            }
        }
        return -1;
    }

    private static String findBoundary(String header) {
        String key = "boundary=";
        int i = header.toLowerCase().indexOf(key);
        if (i < 0) {
            return null;
        }
        String rest = header.substring(i + key.length()).trim();
        int end = rest.indexOf('\r');
        if (end > 0) {
            rest = rest.substring(0, end);
        }
        return rest.replace("\"", "").trim();
    }

    /** 把传输相关信息压成一行，便于在 logcat 里对比 iOS 与 Android 的请求差异。 */
    private static String describeTransfer(String header) {
        String lower = header.toLowerCase();
        StringBuilder sb = new StringBuilder();
        sb.append("len=").append(contentLength(header));
        if (lower.contains("chunked")) {
            sb.append(" chunked");
        }
        if (lower.contains("expect: 100-continue")) {
            sb.append(" expect100");
        }
        sb.append(" boundary=").append(findBoundary(header));
        return sb.toString();
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i > 0 ? s.substring(0, i) : s;
    }

    // ---------- multipart ----------

    /**
     * 从 multipart 里切出第一个 part 的正文，**全程不把整个文件读进内存**：
     * 先用随机读扫出正文区间，再按区间拷贝。
     */
    private File extractMultipart(File raw, String boundary) throws Exception {
        byte[] mark = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        long start = indexOf(raw, mark, 0);
        if (start < 0) {
            return raw;
        }
        long headerEnd = indexOf(raw, new byte[]{'\r', '\n', '\r', '\n'}, start);
        if (headerEnd < 0) {
            return raw;
        }
        long body = headerEnd + 4;
        long end = indexOf(raw, mark, body);
        if (end < 0) {
            end = raw.length();
        }
        if (end - 2 >= body && byteAt(raw, end - 2) == '\r' && byteAt(raw, end - 1) == '\n') {
            end -= 2;
        }
        if (end - body < 4 || byteAt(raw, body) != 'P' || byteAt(raw, body + 1) != 'K') {
            return raw;
        }
        File apk = File.createTempFile("install", ".apk", app.getCacheDir());
        copyRange(raw, body, end - body, apk);
        return apk;
    }

    private static int byteAt(File f, long pos) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(pos);
            return raf.read();
        } finally {
            raf.close();
        }
    }

    /** 在文件里查找字节序列，返回绝对偏移；找不到返回 -1。块间保留 needle-1 字节做跨块匹配。 */
    private static long indexOf(File f, byte[] needle, long from) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            long len = raf.length();
            if (from < 0 || from >= len) {
                return -1;
            }
            raf.seek(from);
            byte[] buf = new byte[64 * 1024];
            int keep = needle.length - 1;
            long base = from;
            int valid = 0;
            while (true) {
                int n = raf.read(buf, valid, buf.length - valid);
                if (n <= 0) {
                    return -1;
                }
                int total = valid + n;
                outer:
                for (int i = 0; i <= total - needle.length; i++) {
                    for (int j = 0; j < needle.length; j++) {
                        if (buf[i + j] != needle[j]) {
                            continue outer;
                        }
                    }
                    return base + i;
                }
                int keepN = Math.min(keep, total);
                System.arraycopy(buf, total - keepN, buf, 0, keepN);
                base += total - keepN;
                valid = keepN;
            }
        } finally {
            raf.close();
        }
    }

    private static void copyRange(File src, long offset, long length, File dst) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(src, "r");
        FileOutputStream fos = new FileOutputStream(dst);
        try {
            raf.seek(offset);
            byte[] buf = new byte[64 * 1024];
            long remain = length;
            while (remain > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n < 0) {
                    break;
                }
                fos.write(buf, 0, n);
                remain -= n;
            }
            fos.flush();
        } finally {
            try {
                fos.close();
            } catch (Exception ignored) {
            }
            try {
                raf.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String readAsset(String name) throws Exception {
        InputStream in = app.getAssets().open(name);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return bos.toString("UTF-8");
    }

    private static void respond(OutputStream out, int code, String type, String body)
            throws Exception {
        byte[] data = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "")
                + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store"
                + "\r\nAccess-Control-Allow-Origin: *"
                + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }
}
