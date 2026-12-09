package com.github.catvod.net;

import androidx.annotation.NonNull;

import com.github.catvod.CatVodHost;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Dns;

public class OkDns implements Dns {

    private final ConcurrentHashMap<String, String> hosts = new ConcurrentHashMap<>();

    public void addAll(List<String> hosts) {
        if (hosts == null) return;
        for (String host : hosts) {
            if (host == null) continue;
            String[] splits = host.split("=", 2);
            if (splits.length == 2) this.hosts.put(splits[0].trim(), splits[1].trim());
        }
    }

    public void clear() {
        hosts.clear();
    }

    private String get(String hostname) {
        String target = hosts.get(hostname);
        if (target != null) return target;
        for (Map.Entry<String, String> entry : hosts.entrySet()) {
            if (hostname.contains(entry.getKey())) return entry.getValue();
        }
        return hostname;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        Dns dns = CatVodHost.customDns() != null ? CatVodHost.customDns() : Dns.SYSTEM;
        List<InetAddress> all = dns.lookup(get(hostname));
        if (all.size() <= 1) return all;
        // Prefer IPv4 addresses ahead of IPv6 to avoid 10s EHOSTUNREACH stalls on TVs/emulators without IPv6 routes
        List<InetAddress> v4 = new ArrayList<>(all.size());
        List<InetAddress> v6 = new ArrayList<>();
        for (InetAddress addr : all) {
            if (addr instanceof Inet4Address) v4.add(addr);
            else v6.add(addr);
        }
        v4.addAll(v6);
        return v4;
    }
}
