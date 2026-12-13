package com.github.catvod;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.text.TextUtils;

import java.lang.ref.WeakReference;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

import okhttp3.Dns;

/**
 * Decoupled host bridge for the CatVod spider & QuickJS runtime.
 * Keeps :catvod completely independent of any specific app UI package.
 */
public final class CatVodHost {

    private static volatile Application sApp;
    private static volatile WeakReference<Activity> sCurrentActivity = new WeakReference<>(null);
    private static volatile int sServerPort = 9978;
    private static volatile Dns sCustomDns = null;

    private CatVodHost() {
    }

    public static void init(Application app, int serverPort) {
        sApp = app;
        if (serverPort > 0) sServerPort = serverPort;
        Proxy.set(sServerPort);
    }

    public static Application app() {
        if (sApp == null) {
            throw new IllegalStateException("CatVodHost.init() must be called in Application.onCreate()");
        }
        return sApp;
    }

    public static void setCurrentActivity(Activity activity) {
        sCurrentActivity = new WeakReference<>(activity);
    }

    public static Activity currentActivity() {
        return sCurrentActivity.get();
    }

    public static void setServerPort(int port) {
        if (port > 0) {
            sServerPort = port;
            Proxy.set(port);
        }
    }

    public static int serverPort() {
        return sServerPort;
    }

    public static void setCustomDns(Dns dns) {
        sCustomDns = dns;
    }

    public static Dns customDns() {
        return sCustomDns;
    }

    public static String getAddress(boolean local) {
        String host = local ? "127.0.0.1" : getLocalIpAddress();
        return "http://" + host + ":" + sServerPort + "/";
    }

    public static SharedPreferences jsPrefs() {
        return app().getSharedPreferences("catvod_js_runtime", Context.MODE_PRIVATE);
    }

    public static String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            String bestIp = null;
            int bestScore = -1;
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() != null ? nif.getName().toLowerCase() : "";
                int ifaceScore = scoreNetworkInterface(name);
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (!TextUtils.isEmpty(ip)) {
                            int score = ifaceScore + (isPrivateLanIp(ip) ? 20 : 0);
                            if (score > bestScore) {
                                bestScore = score;
                                bestIp = ip;
                            }
                        }
                    }
                }
            }
            if (!TextUtils.isEmpty(bestIp)) return bestIp;
        } catch (Throwable ignored) {
        }
        try {
            if (sApp != null) {
                WifiManager wm = (WifiManager) sApp.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null && wm.getConnectionInfo() != null) {
                    int ip = wm.getConnectionInfo().getIpAddress();
                    if (ip != 0) {
                        return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "127.0.0.1";
    }

    private static int scoreNetworkInterface(String name) {
        if (name.startsWith("eth") || name.startsWith("en")) return 100;
        if (name.startsWith("wlan") || name.startsWith("wifi")) return 90;
        if (name.startsWith("p2p") || name.startsWith("ap") || name.startsWith("softap")
                || name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp")
                || name.startsWith("dummy") || name.startsWith("rmnet") || name.startsWith("ccmni")
                || name.startsWith("sit") || name.startsWith("ip_vti") || name.startsWith("ip6tnl")
                || name.startsWith("docker") || name.startsWith("veth")) {
            return 5;
        }
        return 50;
    }

    private static boolean isPrivateLanIp(String ip) {
        return ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.");
    }
}
