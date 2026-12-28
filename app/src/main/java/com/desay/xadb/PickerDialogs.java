package com.desay.xadb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 三个选择器：应用列表、应用内服务列表、屏幕 + 应用。
 *
 * <p>全部从系统实时读取（PackageManager / DisplayManager），不写死任何包名。
 * 应用列表带搜索框，车机上装几十上百个应用也点得动。
 */
final class PickerDialogs {

    interface OnApp {
        void onPick(AppEntry entry);
    }

    interface OnService {
        void onPick(String shortName);
    }

    interface OnDisplayApp {
        void onPick(int displayId, AppEntry entry);
    }

    /** 一条应用记录。 */
    static final class AppEntry {
        String pkg;
        String label;
        /** LAUNCHER 组件，可能为空（没有启动入口的系统组件）。 */
        String component;
        boolean system;
        Drawable icon;
    }

    private PickerDialogs() {
    }

    // ---------- 应用列表 ----------

    static List<AppEntry> loadApps(Context c) {
        PackageManager pm = c.getPackageManager();
        List<AppEntry> out = new ArrayList<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            AppEntry e = new AppEntry();
            e.pkg = ai.packageName;
            e.label = String.valueOf(pm.getApplicationLabel(ai));
            e.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            android.content.Intent li = pm.getLaunchIntentForPackage(ai.packageName);
            if (li != null && li.getComponent() != null) {
                e.component = li.getComponent().flattenToShortString();
            }
            // 图标取自系统缓存，上百个应用也只是一次遍历
            try {
                e.icon = pm.getApplicationIcon(ai);
            } catch (Exception ignored) {
            }
            out.add(e);
        }
        Collections.sort(out, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    /** 应用选择对话框（带搜索）。 */
    static void showApps(final Activity a, String title, final OnApp cb) {
        final List<AppEntry> all = loadApps(a);
        if (all.isEmpty()) {
            MainActivity.toast(a, "读取应用列表失败");
            return;
        }

        LinearLayout root = column(a);
        final EditText search = new EditText(a);
        search.setHint("搜索应用名或包名");
        search.setSingleLine();
        root.addView(search, rowParams(-2));

        final ListView list = new ListView(a);
        root.addView(list, rowParams((int) (a.getResources().getDisplayMetrics().heightPixels * 0.55f)));

        final List<AppEntry> shown = new ArrayList<>();
        shown.addAll(all);
        final AppAdapter adapter = new AppAdapter(a, shown);
        list.setAdapter(adapter);

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String q = s.toString().trim().toLowerCase();
                shown.clear();
                for (AppEntry e : all) {
                    if (q.isEmpty() || e.label.toLowerCase().contains(q)
                            || e.pkg.toLowerCase().contains(q)) {
                        shown.add(e);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });

        final AlertDialog dlg = new AlertDialog.Builder(a)
                .setTitle(title)
                .setView(root)
                .setNegativeButton("取消", null)
                .create();

        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= shown.size()) {
                return;
            }
            AppEntry e = shown.get(pos);
            dlg.dismiss();
            cb.onPick(e);
        });
        dlg.show();
    }

    // ---------- 服务列表 ----------

    /**
     * 列出指定包在 AndroidManifest 里声明的 Service，无障碍 / 通知监听排在前面并打标。
     * 回填的是简写形式（{@code .Xxx}），与无障碍组件写法一致。
     */
    static void showServices(final Activity a, final String pkg, final OnService cb) {
        if (!PermissionHelper.validPackage(pkg)) {
            MainActivity.toast(a, "请先选择包名");
            return;
        }

        final List<String> labels = new ArrayList<>();
        final List<String> vals = new ArrayList<>();

        try {
            PackageInfo pi = a.getPackageManager()
                    .getPackageInfo(pkg, PackageManager.GET_SERVICES);
            if (pi.services != null) {
                List<ServiceItem> items = new ArrayList<>();
                for (ServiceInfo si : pi.services) {
                    int rank = 2;
                    String tag = "";
                    if ("android.permission.BIND_ACCESSIBILITY_SERVICE".equals(si.permission)) {
                        rank = 0;
                        tag = "[无障碍] ";
                    } else if ("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
                            .equals(si.permission)) {
                        rank = 1;
                        tag = "[通知监听] ";
                    }
                    String shortName = si.name.startsWith(pkg + ".")
                            ? "." + si.name.substring(pkg.length() + 1) : si.name;
                    items.add(new ServiceItem(rank, tag + shortName, shortName));
                }
                Collections.sort(items, new Comparator<ServiceItem>() {
                    @Override
                    public int compare(ServiceItem x, ServiceItem y) {
                        return x.rank - y.rank;
                    }
                });
                for (ServiceItem it : items) {
                    labels.add(it.label);
                    vals.add(it.value);
                }
            }
        } catch (Exception ignored) {
        }

        if (labels.isEmpty()) {
            MainActivity.toast(a, pkg + " 没有声明任何 Service");
            return;
        }

        new AlertDialog.Builder(a)
                .setTitle("选择服务（" + pkg + "）")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    d.dismiss();
                    cb.onPick(vals.get(which));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static final class ServiceItem {
        final int rank;
        final String label;
        final String value;

        ServiceItem(int rank, String label, String value) {
            this.rank = rank;
            this.label = label;
            this.value = value;
        }
    }

    // ---------- 屏幕 + 应用 ----------

    /** 先选屏幕，再点应用把它启动到该屏幕。 */
    static void showDisplayApps(final Activity a, final OnDisplayApp cb) {
        DisplayManager dm = (DisplayManager) a.getSystemService(Context.DISPLAY_SERVICE);
        Display[] displays = dm == null ? new Display[0] : dm.getDisplays();

        LinearLayout root = column(a);

        TextViewCompat header = new TextViewCompat(a, "目标屏幕");
        root.addView(header.view);

        final int[] picked = {displays.length > 0 ? displays[0].getDisplayId() : 0};

        ScrollView hs = new ScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        RadioGroup rg = new RadioGroup(a);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        for (Display d : displays) {
            RadioButton rb = new RadioButton(a);
            Display.Mode m = d.getMode();
            String res = m == null ? "" : m.getPhysicalWidth() + "×" + m.getPhysicalHeight();
            rb.setText("屏 " + d.getDisplayId() + "  " + res);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            rb.setTag(d.getDisplayId());
            rb.setChecked(d.getDisplayId() == picked[0]);
            rb.setOnClickListener(v -> picked[0] = (Integer) v.getTag());
            rg.addView(rb, new RadioGroup.LayoutParams(-2, -2));
        }
        hs.addView(rg);
        root.addView(hs, rowParams(-2));

        final List<AppEntry> all = loadApps(a);
        TextViewCompat tip = new TextViewCompat(a, "点应用即投到上面选中的屏幕（需要已开启无线 ADB）");
        tip.view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        root.addView(tip.view);

        final ListView list = new ListView(a);
        root.addView(list, rowParams((int) (a.getResources().getDisplayMetrics().heightPixels * 0.42f)));

        final List<AppEntry> shown = new ArrayList<>();
        for (AppEntry e : all) {
            if (e.component != null) {
                shown.add(e);
            }
        }
        list.setAdapter(new AppAdapter(a, shown));

        final AlertDialog dlg = new AlertDialog.Builder(a)
                .setTitle("多屏检测")
                .setView(root)
                .setNegativeButton("取消", null)
                .create();

        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= shown.size()) {
                return;
            }
            dlg.dismiss();
            cb.onPick(picked[0], shown.get(pos));
        });
        dlg.show();
    }

    // ---------- 小工具 ----------

    /** 简易 TextView 包装，避免再多写 import。 */
    private static final class TextViewCompat {
        final android.widget.TextView view;

        TextViewCompat(Activity a, String text) {
            view = new android.widget.TextView(a);
            view.setText(text);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            int p = dp(a, 4);
            view.setPadding(p, p, p, p);
        }
    }

    private static LinearLayout column(Activity a) {
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(a, 12);
        root.setPadding(p, p, p, 0);
        return root;
    }

    private static LinearLayout.LayoutParams rowParams(int height) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 应用列表适配器：图标 + 应用名 + 包名（系统应用加标注）。
     * 图标来自 PackageManager 的缓存，上百个应用也扛得住。
     */
    private static final class AppAdapter extends BaseAdapter {
        private final Activity activity;
        private final List<AppEntry> data;
        private final int secondaryColor;
        private final int iconSize;

        AppAdapter(Activity a, List<AppEntry> data) {
            this.activity = a;
            this.data = data;
            this.secondaryColor = resolveSecondaryColor(a);
            this.iconSize = dp(a, 44);
        }

        /**
         * 取主题里的次要文字色。直接拿 TypedValue.data 不可靠：attr 可能解析成
         * 资源引用（此时 data 是 resourceId，当颜色用会变成透明，包名整行就看不见了）。
         */
        private static int resolveSecondaryColor(Activity a) {
            TypedValue tv = new TypedValue();
            if (!a.getTheme().resolveAttribute(android.R.attr.textColorSecondary, tv, true)) {
                return 0xFF8A96A3;
            }
            if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return tv.data;
            }
            if (tv.resourceId != 0) {
                try {
                    return a.getResources().getColor(tv.resourceId);
                } catch (Exception ignored) {
                }
            }
            return 0xFF8A96A3;
        }

        @Override
        public int getCount() {
            return data.size();
        }

        @Override
        public AppEntry getItem(int position) {
            return data.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = buildRow();
            }
            Holder h = (Holder) row.getTag();
            AppEntry e = data.get(position);
            h.label.setText(e.label);
            h.pkg.setText(e.system ? e.pkg + "  · 系统" : e.pkg);
            h.icon.setImageDrawable(e.icon);
            return row;
        }

        private View buildRow() {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int p = dp(activity, 10);
            row.setPadding(p, p, p, p);
            row.setMinimumHeight(dp(activity, 60));

            ImageView icon = new ImageView(activity);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(iconSize, iconSize);
            ip.rightMargin = dp(activity, 12);
            row.addView(icon, ip);

            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);

            TextView label = new TextView(activity);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);

            TextView pkg = new TextView(activity);
            pkg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            pkg.setTextColor(secondaryColor);

            col.addView(label);
            col.addView(pkg);
            row.addView(col, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            Holder h = new Holder();
            h.icon = icon;
            h.label = label;
            h.pkg = pkg;
            row.setTag(h);
            return row;
        }
    }

    private static final class Holder {
        ImageView icon;
        TextView label;
        TextView pkg;
    }
}
