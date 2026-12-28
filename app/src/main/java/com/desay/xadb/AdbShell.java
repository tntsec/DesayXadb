package com.desay.xadb;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.zip.CRC32;

/**
 * 极简 ADB 客户端：连「本机 adbd」在 127.0.0.1:5555 的 TCP 端口，以 shell(uid 2000) 身份执行命令。
 *
 * <p>为什么需要它：{@code pm install -i <installer>} 有两道门——
 * <ol>
 *   <li>调用方必须持有 {@code INSTALL_PACKAGES}；</li>
 *   <li>{@code -i} 指定的包必须属于调用方 uid（只有 root(0) / shell(2000) 豁免）。</li>
 * </ol>
 * 普通应用两条都过不去。而 adbd 派生出的 shell 会话天然是 uid 2000，两条都满足，
 * 所以「应用自己连本机 adbd」等价于在电脑上跑 {@code adb shell pm install -i ...}。
 *
 * <p>协议只实现握手 + 单个 shell 服务，够用即可：
 * <pre>
 *   A_CNXN  host::\0            →  device::...（或先来 A_AUTH）
 *   A_AUTH  arg0=1 token        →  用本机私钥做 SHA1withRSA 签名回 A_AUTH(2)
 *   A_AUTH  arg0=3              →  把公钥（adb 的 modulus/exponent 小端格式，base64）回 A_AUTH(3)
 *   A_OPEN  "shell:cmd\0"       →  A_OKAY / A_WRTE* / A_CLSE
 * </pre>
 *
 * <p>注意：这里刻意不在 CNXN 里声明 {@code shell_v2} 等 features，
 * 让 adbd 走 legacy 原始字节流，输出不带 shell 协议包头，免去二次解析。
 */
final class AdbShell {

    /** adbd 的 TCP 端口，与 AdbEnabler 开启时写的 service.adb.tcp.port 保持一致。 */
    static final int ADB_PORT = 5555;

    private static final int A_CNXN = 0x4E584E43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_OPEN = 0x4E45504F; // "OPEN"
    private static final int A_OKAY = 0x59414B4F; // "OKAY"
    private static final int A_CLSE = 0x45534C43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"

    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int HANDSHAKE_TIMEOUT_MS = 6000;
    private static final int SHELL_TIMEOUT_MS = 120_000;
    /** 暂存用的单条短命令（printf / rm / base64 / wc）不该等太久，卡住就快速失败。 */
    private static final int STAGE_TIMEOUT_MS = 20_000;
    private static final int MAX_DATA = 256 * 1024;

    /** 本端（host）侧的流 id。 */
    private static final int LOCAL_ID = 1;
    /** sync 协议：每条消息是 "ID(4 字节) + 长度(4 字节小端) + 数据"。 */
    private static final String SYNC_SEND = "SEND";
    private static final String SYNC_DATA = "DATA";
    private static final String SYNC_DONE = "DONE";
    /** 0100644（rw-r--r--）。 */
    private static final int SYNC_MODE = 33188;
    private static final int SYNC_DATA_MAX = 64 * 1024;
    private static final int SYNC_TIMEOUT_MS = 180_000;

    private static final String KEY_FILE = "adbkey.pk8";

    private AdbShell() {
    }

    /**
     * 连本机 adbd 执行一条 shell 命令。
     *
     * @return 命令的 stdout+stderr 合并输出；连不上/握手失败时返回以
     *         {@code "无法以 shell 身份执行"} 开头的原因说明（调用方据此判断本层是否可用）。
     */
    static String exec(Context c, String command) {
        return exec(c, command, SHELL_TIMEOUT_MS);
    }

    /** 同 {@link #exec(Context, String)}，但可指定单次读超时。 */
    static String exec(Context c, String command, int timeoutMs) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", ADB_PORT), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);

            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String err = handshake(c, in, out);
            if (err != null) {
                return "无法以 shell 身份执行：" + err;
            }

            socket.setSoTimeout(timeoutMs);
            return runService(in, out, "shell:" + command);
        } catch (ConnectException refused) {
            return "无法以 shell 身份执行：adbd 未监听 127.0.0.1:" + ADB_PORT
                    + "（先点「开启无线ADB」，等 adbd 起来）";
        } catch (SocketTimeoutException timeout) {
            return "无法以 shell 身份执行：等 adbd 响应超时";
        } catch (Exception e) {
            return "无法以 shell 身份执行：" + e;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 握手 ----------

    /** @return null 表示握手完成；否则返回失败原因 */
    private static String handshake(Context c, InputStream in, OutputStream out) throws Exception {
        write(out, A_CNXN, 0x01000000, MAX_DATA, "host::\u0000".getBytes("UTF-8"));

        boolean askedForPublicKey = false;
        for (int i = 0; i < 10; i++) {
            Msg m = read(in);
            if (m == null) {
                return "adbd 在握手阶段断开了连接";
            }
            if (m.cmd == A_CNXN) {
                return null;
            }
            if (m.cmd == A_AUTH) {
                if (m.arg0 == 1) {
                    // 设备给了一段随机 token，要么签名，要么（没授权时）后续会要公钥
                    write(out, A_AUTH, 2, 0, sign(c, m.data));
                } else if (m.arg0 == 3) {
                    if (askedForPublicKey) {
                        // 第二次要公钥 = 设备弹窗在等人工点「允许」，我们等不到就走人
                        return "adbd 要求人工确认调试授权（车机上点「允许」后再试）";
                    }
                    askedForPublicKey = true;
                    write(out, A_AUTH, 3, 0, publicKeyBlob(c));
                } else {
                    return "adbd 拒绝授权（AUTH arg0=" + m.arg0 + "）";
                }
                continue;
            }
            if (m.cmd == A_CLSE) {
                return "adbd 关闭了握手";
            }
        }
        return "adbd 握手未完成";
    }

    // ---------- shell 服务 ----------

    private static String runService(InputStream in, OutputStream out, String service)
            throws Exception {
        write(out, A_OPEN, 1, 0, (service + "\u0000").getBytes("UTF-8"));

        ByteArrayOutputStream data = new ByteArrayOutputStream();
        while (true) {
            Msg m = read(in);
            if (m == null) {
                break;
            }
            if (m.cmd == A_WRTE) {
                if (m.data != null) {
                    data.write(m.data);
                }
                // 流控：每收到一段就回 OKAY，adbd 才会继续发
                write(out, A_OKAY, m.arg0, 1, null);
            } else if (m.cmd == A_CLSE) {
                break;
            }
            // A_OKAY：远端已接受该流，无需处理
        }
        return new String(data.toByteArray(), "UTF-8");
    }

    // ---------- 文件暂存 ----------

    /** 传输进度回调（用于把「已传多少」显示到手机页面上）。 */
    interface Progress {
        void onProgress(long done, long total);
    }

    /**
     * 把 APK 暂存到 shell 可读的位置（默认 /data/local/tmp）。
     *
     * <p>为什么必须转存：{@code pm install} 是由 system_server 去打开这个文件路径的，
     * 而应用的私有目录 {@code /data/user/0/<pkg>/cache} 是 0700，shell 和 system 都进不去，
     * 直接传私有路径会报：
     * <pre>Error: Unable to open file: /data/user/0/.../push123.apk
     * Consider using a file under /data/local/tmp/</pre>
     *
     * <p>这里走 adb 原生的 {@code sync} 服务（就是 {@code adb push} 用的那套）：
     * 一条连接、二进制、64KB 一块。早先的实现是 base64 分片 + **每片新开一次连接**，
     * 48KB 就要一次 TCP 握手，几十 MB 的安装包会被拖到几分钟，看起来就像卡死。
     *
     * @return null 表示成功；否则返回失败原因
     */
    static String push(Context c, File local, String remote, Progress progress) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", ADB_PORT), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String err = handshake(c, in, out);
            if (err != null) {
                return "无法以 shell 身份执行：" + err;
            }

            SyncState st = new SyncState();
            startReader(in, out, st);

            // 传输期间读线程可能长时间等包，超时要放宽，否则会被当成断流
            socket.setSoTimeout(SYNC_TIMEOUT_MS);
            write(out, A_OPEN, LOCAL_ID, 0, "sync:\u0000".getBytes("UTF-8"));
            st.awaitCredit();
            if (st.isClosed() || st.remoteId() == 0) {
                return "sync 服务不可用（adbd 拒绝）";
            }

            // SEND "<路径>,<mode>"，mode 33188 = 0100644
            byte[] spec = (remote + "," + SYNC_MODE).getBytes("UTF-8");
            sendSync(out, st, SYNC_SEND, spec);

            FileInputStream fin = new FileInputStream(local);
            try {
                byte[] buf = new byte[SYNC_DATA_MAX];
                long done = 0;
                long total = local.length();
                int n;
                while ((n = fin.read(buf)) > 0) {
                    if (st.isClosed()) {
                        return "传输中断（sync 流已关闭）";
                    }
                    byte[] chunk = new byte[n];
                    System.arraycopy(buf, 0, chunk, 0, n);
                    sendSync(out, st, SYNC_DATA, chunk);
                    done += n;
                    if (progress != null) {
                        progress.onProgress(done, total);
                    }
                }
            } finally {
                fin.close();
            }

            sendSync(out, st, SYNC_DONE, new byte[0]);

            long deadline = System.currentTimeMillis() + SYNC_TIMEOUT_MS;
            while (!st.isClosed() && st.responseLength() < 8
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            byte[] resp = st.response();
            if (resp.length < 8) {
                return "sync 传输无响应（已发 " + local.length() + " 字节）";
            }
            String id = new String(resp, 0, 4, "US-ASCII");
            int len = le32(resp, 4);
            if ("OKAY".equals(id)) {
                return null;
            }
            String msg = (len > 0 && resp.length >= 8 + len)
                    ? new String(resp, 8, len, "UTF-8") : "";
            return "sync 写入失败: " + id + " " + msg;
        } catch (Exception e) {
            return "暂存异常: " + e;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 读线程：处理 OKAY 流控、把远端返回的 sync 状态收集起来。 */
    private static void startReader(final InputStream in, final OutputStream out,
                                    final SyncState st) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (true) {
                        Msg m = read(in);
                        if (m == null) {
                            break;
                        }
                        if (m.cmd == A_OKAY) {
                            st.addCredit(m.arg0);
                        } else if (m.cmd == A_WRTE) {
                            st.append(m.data);
                            synchronized (out) {
                                write(out, A_OKAY, m.arg0, LOCAL_ID, null);
                            }
                        } else if (m.cmd == A_CLSE) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    st.close();
                }
            }
        }, "desay-adb-sync");
        t.setDaemon(true);
        t.start();
    }

    private static void sendSync(OutputStream out, SyncState st, String id, byte[] data)
            throws Exception {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(8 + data.length);
        frame.write(id.getBytes("US-ASCII"));
        frame.write(u32le(data.length));
        if (data.length > 0) {
            frame.write(data);
        }
        st.awaitCredit();
        if (!st.isClosed() && st.remainingCredit() <= 0) {
            throw new Exception("等待 adbd 流控超时");
        }
        st.useCredit();
        synchronized (out) {
            write(out, A_WRTE, LOCAL_ID, st.remoteId(), frame.toByteArray());
        }
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }

    /** sync 流的共享状态：可用额度、远端 id、返回数据、是否已关闭。 */
    private static final class SyncState {
        private final ByteArrayOutputStream response = new ByteArrayOutputStream();
        private int credits = 0;   // 初始为 0：必须等 OPEN 的 OKAY 拿到远端 id 才能发数据
        private int remoteId;
        private boolean closed;

        synchronized void addCredit(int remote) {
            remoteId = remote;
            credits++;
            notifyAll();
        }

        synchronized void consume() {
            if (credits > 0) {
                credits--;
            }
        }

        synchronized void append(byte[] d) {
            if (d != null && d.length > 0) {
                response.write(d, 0, d.length);
            }
        }

        synchronized void close() {
            closed = true;
            notifyAll();
        }

        synchronized boolean isClosed() {
            return closed;
        }

        synchronized int remoteId() {
            return remoteId;
        }

        synchronized int remainingCredit() {
            return credits;
        }

        synchronized int responseLength() {
            return response.size();
        }

        synchronized byte[] response() {
            return response.toByteArray();
        }

        synchronized void awaitCredit() throws InterruptedException {
            long deadline = System.currentTimeMillis() + 30_000;
            while (credits <= 0 && !closed) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    return;
                }
                wait(remain);
            }
        }

        synchronized void useCredit() {
            consume();
        }
    }

    // ---------- 密钥 ----------

    private static PrivateKey privateKey(Context c) throws Exception {
        File f = new File(c.getFilesDir(), KEY_FILE);
        byte[] pk8;
        if (f.isFile() && f.length() > 0) {
            pk8 = new byte[(int) f.length()];
            FileInputStream fin = new FileInputStream(f);
            int off = 0;
            while (off < pk8.length) {
                int n = fin.read(pk8, off, pk8.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            fin.close();
        } else {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            KeyPair kp = gen.generateKeyPair();
            pk8 = kp.getPrivate().getEncoded();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(pk8);
            fos.close();
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pk8));
    }

    private static byte[] sign(Context c, byte[] token) throws Exception {
        PrivateKey key = privateKey(c);
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(key);
        sig.update(token);
        return sig.sign();
    }

    /** adb 的公钥体：uint32(len_n) + n(小端) + uint32(len_e) + e(小端)，再 base64，末尾补 \0。 */
    private static byte[] publicKeyBlob(Context c) throws Exception {
        RSAPrivateCrtKey key = (RSAPrivateCrtKey) privateKey(c);
        byte[] n = littleEndian(key.getModulus().toByteArray());
        byte[] e = littleEndian(key.getPublicExponent().toByteArray());

        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        blob.write(u32le(n.length));
        blob.write(n);
        blob.write(u32le(e.length));
        blob.write(e);

        byte[] b64 = Base64.encode(blob.toByteArray(), Base64.NO_WRAP);
        byte[] withNul = new byte[b64.length + 1];
        System.arraycopy(b64, 0, withNul, 0, b64.length);
        return withNul;
    }

    /** BigInteger.toByteArray() 是大端补码，去掉多余前导 0 后翻成小端。 */
    private static byte[] littleEndian(byte[] bigEndian) {
        int start = 0;
        while (start < bigEndian.length - 1 && bigEndian[start] == 0) {
            start++;
        }
        int len = bigEndian.length - start;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = bigEndian[bigEndian.length - 1 - i];
        }
        return out;
    }

    private static byte[] u32le(int v) {
        return new byte[]{(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
    }

    // ---------- 帧读写 ----------

    private static final class Msg {
        int cmd;
        int arg0;
        int arg1;
        byte[] data;
    }

    private static void write(OutputStream out, int cmd, int arg0, int arg1, byte[] data)
            throws Exception {
        int len = data == null ? 0 : data.length;
        CRC32 crc = new CRC32();
        if (data != null) {
            crc.update(data);
        }
        ByteBuffer buf = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt((int) crc.getValue());
        buf.putInt(cmd ^ 0xFFFFFFFF);
        if (data != null) {
            buf.put(data);
        }
        out.write(buf.array());
        out.flush();
    }

    private static Msg read(InputStream in) throws Exception {
        byte[] head = new byte[24];
        if (!readFully(in, head)) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = buf.getInt();
        m.arg0 = buf.getInt();
        m.arg1 = buf.getInt();
        int len = buf.getInt();
        buf.getInt(); // crc32，adbd 自己会校验，接收侧不校验
        int magic = buf.getInt();
        if ((m.cmd ^ magic) != 0xFFFFFFFF) {
            throw new Exception("ADB 帧魔数不匹配");
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new Exception("ADB 帧长度异常: " + len);
        }
        if (len > 0) {
            m.data = new byte[len];
            if (!readFully(in, m.data)) {
                return null;
            }
        }
        return m;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }
}
