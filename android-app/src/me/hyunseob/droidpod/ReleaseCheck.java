package me.hyunseob.droidpod;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 检查 GitHub 最新 Release 版本并保存作者主页常量（纯 Java，零 Android 依赖便于 JVM 单测）。 */
public final class ReleaseCheck {
    public static final String RELEASES_API = "https://api.github.com/repos/yangzhanyu1994/AgentHand/releases/latest";
    public static final String RELEASES_PAGE = "https://github.com/yangzhanyu1994/AgentHand/releases/latest";
    public static final String AUTHOR_NAME = "Yangzhanyu";
    public static final String AUTHOR_HANDLE = "@Yangzhanyucfoz";
    public static final String AUTHOR_X_URL = "https://x.com/Yangzhanyucfoz";
    /** 自动检查更新默认间隔：6 小时。 */
    public static final long AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;

    private static final Pattern TAG_NAME = Pattern.compile("\"tag_name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern RELEASE_URL = Pattern.compile("\"html_url\"\\s*:\\s*\"(https://github\\.com/[^\"\\\\]+/releases/tag/[^\"\\\\]+)\"");
    private static final Pattern APK_URL = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"(https://github\\.com/[^\"\\\\]+\\.apk)\"");

    private ReleaseCheck() {}

    public static final class ReleaseInfo {
        public final String tag;
        public final String version;
        public final String downloadUrl;
        public final String pageUrl;

        public ReleaseInfo(String tag, String version, String downloadUrl, String pageUrl) {
            this.tag = tag;
            this.version = version;
            this.downloadUrl = downloadUrl;
            this.pageUrl = pageUrl;
        }
    }

    /** 语义化版本对比：当 latest 严格大于 current 时返回 true。 */
    public static boolean isNewer(String current, String latest) {
        int[] cur = parseVersionParts(current);
        int[] lat = parseVersionParts(latest);
        if (cur == null || lat == null) return false;
        int len = Math.max(cur.length, lat.length);
        for (int i = 0; i < len; i++) {
            int c = i < cur.length ? cur[i] : 0;
            int l = i < lat.length ? lat[i] : 0;
            if (l != c) return l > c;
        }
        return false;
    }

    private static int[] parseVersionParts(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int dash = s.indexOf('-');
        if (dash >= 0) s = s.substring(0, dash);
        int plus = s.indexOf('+');
        if (plus >= 0) s = s.substring(0, plus);
        if (s.isEmpty()) return null;
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
                if (out[i] < 0) return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    /** 从 GitHub Releases API JSON 提取最新标签、Release 页与 APK 下载地址。 */
    public static ReleaseInfo parseLatestReleaseJson(String json) {
        if (json == null || json.isEmpty()) return null;
        Matcher tagM = TAG_NAME.matcher(json);
        if (!tagM.find()) return null;
        String tag = tagM.group(1).trim();
        if (tag.isEmpty()) return null;
        String ver = (tag.startsWith("v") || tag.startsWith("V")) ? tag.substring(1) : tag;

        String page = RELEASES_PAGE;
        Matcher pageM = RELEASE_URL.matcher(json);
        if (pageM.find()) page = sanitizeGitHubUrl(pageM.group(1));

        String dl = page;
        Matcher apkM = APK_URL.matcher(json);
        if (apkM.find()) dl = sanitizeGitHubUrl(apkM.group(1));

        return new ReleaseInfo(tag, ver, dl, page);
    }

    private static String sanitizeGitHubUrl(String url) {
        if (url != null && url.startsWith("https://github.com/yangzhanyu1994/AgentHand/")) {
            return url;
        }
        return RELEASES_PAGE;
    }

    /** 判断当前是否已到达下一次静默自动检查更新的时间（首次或时钟回拨均立即触发）。 */
    public static boolean shouldAutoCheck(long nowMs, long lastCheckedMs, long intervalMs) {
        if (lastCheckedMs <= 0L || nowMs < lastCheckedMs) return true;
        return nowMs - lastCheckedMs >= Math.max(60_000L, intervalMs);
    }

    /** 阻塞查询最新 Release（仅在后台线程调用）。 */
    public static ReleaseInfo fetchLatest(int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(RELEASES_API).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "AgentHand-Android");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new java.io.IOException("HTTP " + code);
        }
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0 && buf.size() < 256 * 1024) {
                buf.write(chunk, 0, n);
            }
            return parseLatestReleaseJson(buf.toString(StandardCharsets.UTF_8.name()));
        } finally {
            conn.disconnect();
        }
    }
}
