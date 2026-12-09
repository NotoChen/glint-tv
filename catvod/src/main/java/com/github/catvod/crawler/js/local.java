package com.github.catvod.crawler.js;

import androidx.annotation.Keep;

import com.github.catvod.CatVodHost;
import com.whl.quickjs.wrapper.Function;

public class local {
    @Keep
    @Function
    public void delete(String str, String str2) {
        try {
            CatVodHost.jsPrefs().edit().remove("jsRuntime_" + str + "_" + str2).apply();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Keep
    @Function
    public String get(String str, String str2) {
        try {
            return CatVodHost.jsPrefs().getString("jsRuntime_" + str + "_" + str2, "");
        } catch (Exception e) {
            return str2 == null ? "" : str2;
        }
    }

    @Keep
    @Function
    public void set(String str, String str2, String str3) {
        try {
            CatVodHost.jsPrefs().edit().putString("jsRuntime_" + str + "_" + str2, str3).apply();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
