package com.github.catvod;

public class Proxy {

    private static int port = 9978;

    public static void set(int port) {
        if (port > 0) Proxy.port = port;
    }

    public static int getPort() {
        return port > 0 ? port : CatVodHost.serverPort();
    }

    public static String getUrl(boolean local) {
        return "http://" + (local ? "127.0.0.1" : getIp()) + ":" + getPort() + "/proxy";
    }

    private static String getIp() {
        try {
            return CatVodHost.getLocalIpAddress();
        } catch (Throwable th) {
            return "127.0.0.1";
        }
    }
}
