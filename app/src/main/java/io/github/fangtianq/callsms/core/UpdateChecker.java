package io.github.fangtianq.callsms.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 检查更新：优先读 LSPosed 官方模块仓库的索引 JSON（Release 列表），
 * 失败再退回源码仓库的 GitHub Release。两个源都不通时把原因带回去给 UI 显示。
 *
 * 注意：网络请求必须放在后台线程，别在主线程调用 check()。
 */
public final class UpdateChecker {

    /** LSPosed 模块主页，用户点「去下载」跳这里 */
    public static final String MODULE_HOME =
            "https://modules.lsposed.org/module/io.github.fangtianq.callsms";

    /** 源码仓库主页，「关于」里点 GitHub 跳这里 */
    public static final String GITHUB_HOME = "https://github.com/fangtianq/LSP_CallSmsManager";

    private static final String LSP_INDEX =
            "https://modules.lsposed.org/module/io.github.fangtianq.callsms.json";
    private static final String GH_LATEST =
            "https://api.github.com/repos/fangtianq/LSP_CallSmsManager/releases/latest";

    private UpdateChecker() {
    }

    public static final class Result {
        /** 远端版本号，如 1.1.10；null 表示两个源都没取到 */
        public final String latest;
        /** 远端是否比本地新 */
        public final boolean newer;
        /** 失败原因（latest == null 时才有） */
        public final String error;

        Result(String latest, boolean newer, String error) {
            this.latest = latest;
            this.newer = newer;
            this.error = error;
        }
    }

    public static Result check(String currentVersion) {
        String firstError = null;

        // 主源：LSPosed 官网索引。releases 按发布时间倒序，第一条就是最新版。
        try {
            JSONObject o = new JSONObject(http(LSP_INDEX));
            String latest = null;
            JSONArray arr = o.optJSONArray("releases");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null || r.optBoolean("isDraft", false)) {
                        continue;
                    }
                    String v = r.optString("name", "");
                    if (!v.trim().isEmpty()) {
                        latest = v.trim();
                        break;
                    }
                }
            }
            if (latest == null) {
                JSONObject lr = o.optJSONObject("latestRelease");
                if (lr != null) {
                    latest = lr.optString("name", "").trim();
                }
            }
            if (!isEmpty(latest)) {
                return new Result(latest, newer(latest, currentVersion), null);
            }
        } catch (Throwable t) {
            firstError = brief(t);
        }

        // 备源：源码仓库的 Release（tag 形如 v1.1.10）
        try {
            String tag = new JSONObject(http(GH_LATEST)).optString("tag_name", "");
            String v = tag.trim();
            if (v.startsWith("v") || v.startsWith("V")) {
                v = v.substring(1);
            }
            if (!isEmpty(v)) {
                return new Result(v, newer(v, currentVersion), null);
            }
        } catch (Throwable t) {
            String e = brief(t);
            firstError = firstError == null ? e : firstError + "；" + e;
        }

        return new Result(null, false,
                firstError == null ? "没有取到版本信息" : firstError);
    }

    /** 版本号逐段按数字比：1.1.10 > 1.1.9 */
    public static boolean newer(String remote, String local) {
        int[] a = parts(remote);
        int[] b = parts(local);
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return x > y;
            }
        }
        return false;
    }

    private static int[] parts(String v) {
        if (v == null) {
            return new int[0];
        }
        String s = v.trim().replaceFirst("^[vV]", "");
        String[] raw = s.split("[^0-9]+");
        // split 遇到前导分隔符会给出空串（如 "release 1.1.11"），跳过，别让 0 顶到最前面
        java.util.List<Integer> list = new java.util.ArrayList<>();
        for (String r : raw) {
            if (r.isEmpty()) {
                continue;
            }
            try {
                list.add(Integer.parseInt(r));
            } catch (Throwable ignored) {
                list.add(0);
            }
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    private static String http(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("User-Agent", "FTQCallSmsManager");
        conn.setRequestProperty("Accept", "application/json");
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            InputStream is = conn.getInputStream();
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
                if (sb.length() > 300000) {
                    break;
                }
            }
            r.close();
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = t.getClass().getSimpleName();
        }
        if (m.length() > 90) {
            m = m.substring(0, 90) + "…";
        }
        return m.replace('\n', ' ');
    }
}
