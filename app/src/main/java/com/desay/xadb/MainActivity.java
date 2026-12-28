package com.desay.xadb;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 德赛西威无线ADB按钮加大版。
 * 交互要点：点击「开启无线 ADB」并成功后，
 *   - 左栏常驻显示 IP 与端口（每 2 秒刷新，IP 变化时同步更新二维码）
 *   - 右栏生成扫码上传安装用的二维码
 * 未开启时不展示上述信息。
 */
public class MainActivity extends Activity {
    private static final int REFRESH_MS = 2000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuf = new StringBuilder();

    private TextView tvStatus;
    private TextView tvIp;
    private TextView tvPorts;
    private TextView tvAdbCmd;
    private TextView tvLog;
    private TextView tvQrUrl;
    private TextView tvQrPlaceholder;
    private ImageView ivQr;
    private View ipPanel;
    private View dotStatus;
    private View qrPanel;

    // 权限设置区
    private EditText etPkg;
    private EditText etService;
    private IosSwitch cbWindow;
    private IosSwitch cbUsage;
    private IosSwitch cbStorage;
    private IosSwitch cbFine;
    private IosSwitch cbCoarse;
    private IosSwitch cbNotify;
    private IosSwitch cbAccess;
    private TextView btnPermApply;
    private TextView tvPermLog;
    private android.widget.ScrollView svRight;

    private boolean enabled;
    private boolean busy;
    private String shownUrl;

    private final ExecutorService netExec = Executors.newSingleThreadExecutor();

    /** 取地址放到后台线程，避免每 2 秒在 UI 线程枚举网卡造成掉帧。 */
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshAsync();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        tvIp = findViewById(R.id.tv_ip);
        tvPorts = findViewById(R.id.tv_ports);
        tvAdbCmd = findViewById(R.id.tv_adb_cmd);
        tvLog = findViewById(R.id.tv_log);
        tvQrUrl = findViewById(R.id.tv_qr_url);
        tvQrPlaceholder = findViewById(R.id.tv_qr_placeholder);
        ivQr = findViewById(R.id.iv_qr);
        dotStatus = findViewById(R.id.dot_status);
        ipPanel = findViewById(R.id.ip_panel);
        qrPanel = findViewById(R.id.qr_panel);
        tvLog.setMovementMethod(new ScrollingMovementMethod());

        findViewById(R.id.btn_enable).setOnClickListener(v -> doEnable());
        findViewById(R.id.btn_disable).setOnClickListener(v -> doDisable());
        findViewById(R.id.btn_home).setOnClickListener(v -> goHome());
        findViewById(R.id.btn_exit).setOnClickListener(v -> doExit());
        findViewById(R.id.btn_all_apps).setOnClickListener(v -> showAllApps());
        findViewById(R.id.btn_multi_display).setOnClickListener(v -> showMultiDisplay());

        bindPermissionPanel();

        if (AdbEnabler.isEnabled()) {
            restoreEnabled("无线 ADB 已处于开启状态，恢复显示");
        } else {
            showPanels(false);
            tvStatus.setText(R.string.status_idle);
            // 车机上 app 域读不到属性、主线程又做不了 socket 探测，
            // 这里把探测放到后台再确认一次，避免明明开着却显示未开启。
            new Thread(() -> {
                final boolean on = AdbEnabler.isUsable(this);
                if (on) {
                    ui.post(() -> {
                        if (!enabled) {
                            restoreEnabled("检测到 adbd 已在 5555 监听，恢复显示");
                        }
                    });
                }
            }, "desay-adb-restore").start();
        }
    }

    /** 切到「已开启」界面状态。 */
    private void restoreEnabled(String reason) {
        enabled = true;
        tvStatus.setText(R.string.status_ok);
        showPanels(true);
        startService(new Intent(this, InstallService.class));
        ui.removeCallbacks(refreshTask);
        ui.post(refreshTask);
        log(reason);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (enabled) {
            ui.removeCallbacks(refreshTask);
            ui.post(refreshTask);
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(refreshTask);
        netExec.shutdownNow();
        super.onDestroy();
    }

    private void doEnable() {
        if (busy) {
            return;
        }
        busy = true;
        tvStatus.setText(R.string.status_busy);
        log("开始开启无线 ADB…");
        new Thread(() -> {
            AdbEnabler.Result r = AdbEnabler.enable();
            ui.post(() -> {
                busy = false;
                log(r.detail);
                if (r.ok) {
                    enabled = true;
                    tvStatus.setText(getString(R.string.status_ok) + "（" + r.method + "）");
                    startService(new Intent(this, InstallService.class));
                    showPanels(true);
                    ui.removeCallbacks(refreshTask);
                    ui.post(refreshTask);
                } else {
                    enabled = false;
                    tvStatus.setText(R.string.status_fail);
                    showPanels(false);
                }
            });
        }, "desay-adb-enable").start();
    }

    private void doDisable() {
        if (busy) {
            return;
        }
        busy = true;
        tvStatus.setText("正在关闭无线 ADB…");
        new Thread(() -> {
            AdbEnabler.Result r = AdbEnabler.disable();
            ui.post(() -> {
                busy = false;
                log(r.detail);
                enabled = false;
                ui.removeCallbacks(refreshTask);
                stopService(new Intent(this, InstallService.class));
                showPanels(false);
                tvStatus.setText(r.ok ? R.string.status_off : R.string.status_fail);
            });
        }, "desay-adb-disable").start();
    }

    /** 返回车机桌面。不改变无线 ADB 状态，扫码安装服务仍在后台运行。 */
    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(home);
        } catch (Exception e) {
            log("返回桌面失败：" + e);
        }
    }

    /**
     * 退出应用：停掉承载上传服务的常驻前台服务、结束界面。
     * 无线 ADB 保持开启（要关请先点「关闭无线 ADB」）。
     */    private void doExit() {
        ui.removeCallbacks(refreshTask);
        try {
            stopService(new Intent(this, InstallService.class));
        } catch (Exception ignored) {
        }
        finishAffinity();
    }

    /** 全部应用（含系统应用）：选中即启动。 */
    private void showAllApps() {
        PickerDialogs.showApps(this, "全部应用（含系统）", e -> {
            if (e.component == null) {
                toast(this, e.label + " 没有启动入口");
                return;
            }
            try {
                android.content.ComponentName cn =
                        android.content.ComponentName.unflattenFromString(e.component);
                if (cn == null) {
                    toast(this, "组件解析失败：" + e.component);
                    return;
                }
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_LAUNCHER);
                i.setComponent(cn);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                log("已启动：" + e.label + "（" + e.pkg + "）");
            } catch (Exception ex) {
                toast(this, "启动失败：" + ex);
                log("启动失败 " + e.pkg + "：" + ex);
            }
        });
    }

    /**
     * 多屏检测：先选屏幕，再点应用把它投到那块屏。
     *
     * <p>用的是 {@code am start --display N}（shell 身份）。普通应用直接调
     * {@code ActivityOptions.setLaunchDisplayId} 去启动**别人**的 Activity 会被系统拦，
     * 走 shell 就没这个限制，和电脑上敲 {@code adb shell am start --display} 等价。
     */
    private void showMultiDisplay() {
        withAdb(this::pickDisplayTarget, "多屏检测");
    }

    private void pickDisplayTarget() {
        PickerDialogs.showDisplayApps(this, (displayId, e) -> {
            final String cmd = "am start --display " + displayId + " -n " + e.component;
            toast(this, "投送到屏幕 " + displayId + "…");
            new Thread(() -> {
                String out = PermissionHelper.run(this, cmd);
                ui.post(() -> {
                    String line = out == null ? "" : out.trim();
                    int nl = line.indexOf('\n');
                    String head = nl > 0 ? line.substring(0, nl) : line;
                    log("多屏 屏" + displayId + " ← " + e.label + "：" + head);
                    String lower = line.toLowerCase();
                    if (lower.contains("error") || lower.contains("exception")
                            || lower.contains("unable") || lower.contains("does not exist")) {
                        toast(this, "投送失败，详见左侧日志");
                    }
                });
            }, "desay-display").start();
        });
    }

    /**
     * 在 adbd 通道确实可用时执行动作。
     *
     * <p>不能直接在主线程用 {@code AdbEnabler.isEnabled()} 判：主线程做 socket 探测会抛
     * NetworkOnMainThreadException（被 catch 吞成"无法判断"），而车机上 app 域又读不到
     * {@code service.adb.tcp.port}，两条路同时断 → 明明开着也报"未开启"。
     * 这里把判定挪到后台线程，并且以「真能执行一条命令」为准，与实际要用的通道完全一致。
     */
    private void withAdb(final Runnable action, final String what) {
        // 一律到后台线程做真实探测：主线程判不了（socket 会被 NetworkOnMainThread 拦掉），
        // 属性在车机上又常常读不到。只有「真能执行一条命令」才是可靠的判据。
        new Thread(() -> {
            final boolean ok = AdbEnabler.isUsable(this);
            ui.post(() -> {
                if (ok) {
                    action.run();
                } else {
                    toast(this, what + "需要先开启无线 ADB");
                    log(what + "：adbd 不可用（5555 未监听或授权被拒）");
                }
            });
        }, "desay-adb-check").start();
    }

    static void toast(android.content.Context c, String msg) {
        android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_SHORT).show();
    }

    // ---------- 权限设置 ----------

    private void bindPermissionPanel() {
        etPkg = findViewById(R.id.et_pkg);
        etService = findViewById(R.id.et_service);
        cbWindow = findViewById(R.id.cb_window);
        cbUsage = findViewById(R.id.cb_usage);
        cbStorage = findViewById(R.id.cb_storage);
        cbFine = findViewById(R.id.cb_fine);
        cbCoarse = findViewById(R.id.cb_coarse);
        cbNotify = findViewById(R.id.cb_notify);
        cbAccess = findViewById(R.id.cb_access);
        btnPermApply = findViewById(R.id.btn_perm_apply);
        tvPermLog = findViewById(R.id.tv_perm_log);
        svRight = findViewById(R.id.sv_right);

        etPkg.setText(getPreferences(MODE_PRIVATE).getString("last_pkg", ""));
        etService.setText(getPreferences(MODE_PRIVATE).getString("last_svc", ""));
        tvPermLog.setText("勾选要授予的权限，点击包名 / 服务类从系统里选，"
                + "再点下面的按钮。命令走本机 adbd 的 shell 身份，不需要 root。");

        // 整行可点：行高 48dp，比只让文字区域响应灵敏得多
        findViewById(R.id.row_pkg).setOnClickListener(v ->
                PickerDialogs.showApps(this, "选择应用（包名）", e -> {
                    etPkg.setText(e.pkg);
                    etService.setText("");
                }));

        findViewById(R.id.row_service).setOnClickListener(v ->
                PickerDialogs.showServices(this,
                        etPkg.getText().toString().trim(),
                        svc -> etService.setText(svc)));

        btnPermApply.setOnClickListener(v -> doApplyPermissions());
    }

    private void setPermLog(String s) {
        tvPermLog.setText(s);
    }

    /**
     * 按勾选项执行权限授予。
     *
     * <p>逐条执行、逐条回显，失败项保留原始报错，不做整体回滚
     * （这些命令彼此独立，已成功的没必要撤回）。
     */
    private void doApplyPermissions() {
        final String pkg = etPkg.getText().toString().trim();
        final String svc = etService.getText().toString().trim();

        if (!PermissionHelper.validPackage(pkg)) {
            setPermLog("包名不合法。示例：ov.dash");
            return;
        }
        if (!svc.isEmpty() && !PermissionHelper.validService(svc)) {
            setPermLog("服务类不合法，只能含字母、数字、下划线和点。示例：.MediaListener");
            return;
        }

        final boolean w = cbWindow.isChecked();
        final boolean u = cbUsage.isChecked();
        final boolean s = cbStorage.isChecked();
        final boolean f = cbFine.isChecked();
        final boolean co = cbCoarse.isChecked();
        final boolean n = cbNotify.isChecked();
        final boolean a = cbAccess.isChecked();
        if (!(w || u || s || f || co || n || a)) {
            setPermLog("请至少勾选一项权限");
            return;
        }
        if ((n || a) && svc.isEmpty()) {
            setPermLog("勾选了通知监听 / 无障碍，必须填服务类，例如 .MediaListener");
            return;
        }
        withAdb(() -> runApplyOnAdb(pkg, svc, w, u, s, f, co, n, a), "权限设置");
    }

    /** 确认 adbd 通道可用后再真正执行。 */
    private void runApplyOnAdb(final String pkg, final String svc,
                               final boolean w, final boolean u, final boolean s,
                               final boolean f, final boolean co,
                               final boolean n, final boolean a) {
        getPreferences(MODE_PRIVATE).edit()
                .putString("last_pkg", pkg)
                .putString("last_svc", svc)
                .apply();

        btnPermApply.setEnabled(false);
        btnPermApply.setText("执行中…");
        setPermLog("开始执行…");

        new Thread(() -> {
            final StringBuilder buf = new StringBuilder();
            PermissionHelper.Sink sink = line -> {
                synchronized (buf) {
                    buf.append(line).append('\n');
                    final String text = buf.toString();
                    ui.post(() -> {
                        tvPermLog.setText(text);
                        scrollToLog();
                    });
                }
            };

            final boolean allOk = PermissionHelper.apply(
                    MainActivity.this, pkg, svc, w, u, s, f, co, n, a, sink);

            final String result;
            synchronized (buf) {
                buf.append(allOk ? "\n✔ 全部完成" : "\n✘ 有失败项，见上方明细");
                result = buf.toString();
            }
            ui.post(() -> {
                tvPermLog.setText(result);
                btnPermApply.setEnabled(true);
                btnPermApply.setText(R.string.perm_apply);
                scrollToLog();
                log("权限设置：" + (allOk ? "全部成功" : "部分失败") + "（" + pkg + "）");
            });
        }, "desay-perm").start();
    }

    /** 结果区在最下方，执行后自动滚到底，否则用户看不到输出。 */
    private void scrollToLog() {
        if (svRight != null) {
            svRight.post(() -> svRight.fullScroll(View.FOCUS_DOWN));
        }
    }

    /** 后台取一次 IP / 端口，回到主线程渲染，然后安排下一次刷新。 */
    private void refreshAsync() {
        if (!enabled) {
            return;
        }
        netExec.execute(() -> {
            final String ip = NetUtil.ipv4(MainActivity.this);
            final int port = AdbEnabler.currentPort();
            ui.post(() -> {
                if (!enabled) {
                    return;
                }
                applyAddress(ip, port);
                ui.postDelayed(refreshTask, REFRESH_MS);
            });
        });
    }

    /** 刷新左侧的 IP / 端口，并在地址变化时重画二维码。 */
    private void applyAddress(String ip, int port) {
        int adbPort = port > 0 ? port : AdbEnabler.ADB_PORT;
        tvPorts.setText("ADB 端口 " + adbPort + " · 安装服务 " + HttpInstallServer.PORT);

        if (ip == null) {
            tvIp.setText(R.string.ip_wait);
            tvAdbCmd.setText("");
            return;
        }
        tvIp.setText(ip);
        tvAdbCmd.setText("adb connect " + ip + ":" + adbPort);

        String url = "http://" + ip + ":" + HttpInstallServer.PORT + "/";
        if (!url.equals(shownUrl)) {
            shownUrl = url;
            Bitmap bmp = QrUtil.encode(url, 560);
            if (bmp != null) {
                ivQr.setImageBitmap(bmp);
            }
            tvQrUrl.setText(url);
            log("扫码安装地址：" + url);
        }
    }

    private void showPanels(boolean on) {
        if (dotStatus != null) {
            dotStatus.setBackgroundResource(on ? R.drawable.dot_success : R.drawable.dot_idle);
        }
        ipPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        qrPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        tvQrPlaceholder.setVisibility(on ? View.GONE : View.VISIBLE);
        if (!on) {
            ivQr.setImageBitmap(null);
            tvQrUrl.setText("");
            tvAdbCmd.setText("");
            shownUrl = null;
        }
    }

    private void log(String s) {
        if (s == null || s.isEmpty()) {
            return;
        }
        logBuf.append(s);
        if (!s.endsWith("\n")) {
            logBuf.append('\n');
        }
        if (logBuf.length() > 6000) {
            logBuf.delete(0, logBuf.length() - 6000);
        }
        tvLog.setText(logBuf.toString());
    }
}
