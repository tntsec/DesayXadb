package com.desay.xadb;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class NetUtil {
    private NetUtil() {}

    /**
     * 取本机 IPv4：先问 Wi-Fi/热点，再枚举网卡（优先 wlan/ap/eth 这类对外可达的）。
     * 车机上 Wi-Fi 与热点切换很频繁，所以每次刷新都重新取。
     */
    static String ipv4(Context context) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return fmt(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName() == null ? "" : nif.getName();
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (isPreferred(name)) {
                        preferred.add(ip);
                    } else {
                        others.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (!preferred.isEmpty()) {
            return preferred.get(0);
        }
        return others.isEmpty() ? null : others.get(0);
    }

    private static boolean isPreferred(String name) {
        return name.startsWith("wlan") || name.startsWith("ap")
                || name.startsWith("swlan") || name.startsWith("eth");
    }

    private static String fmt(int ip) {
        return String.format("%d.%d.%d.%d",
                ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
    }

    static boolean hasNetwork(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        NetworkInfo n = cm.getActiveNetworkInfo();
        return n != null && n.isConnected();
    }
}
