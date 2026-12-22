package me.hyunseob.droidpod;

import java.net.URI;
import java.util.Locale;

/**
 * Checks on the links the app opens in a browser on the user's behalf. They
 * come from tsfunnel, which gets them from Tailscale; the check makes sure
 * nothing else can ever be opened by the sign-in and help buttons.
 */
final class SafeUrls {
    private SafeUrls() {
    }

    /** An https link on tailscale.com or one of its subdomains, with no user info or port. */
    static boolean isTailscale(String url) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') return false;
        }
        try {
            URI u = new URI(url);
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            if (u.getRawUserInfo() != null || u.getPort() != -1) return false;
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("tailscale.com") || host.endsWith(".tailscale.com");
        } catch (Exception e) {
            return false;
        }
    }

    /** The link, or an empty string when it is not one the app may open. */
    static String tailscaleOrEmpty(String url) {
        return isTailscale(url) ? url : "";
    }

    /** 校验本地极速代理模型 Base URL（允许公网、局域网与 Tailnet，拒绝本机 loopback/unspecified）。 */
    static boolean looksLikeAgentBaseUrl(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 512) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') return false;
        }
        try {
            URI u = new URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
            if (u.getRawUserInfo() != null) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            String norm = normalizeAgentHost(host);
            if (norm.equals("localhost") || norm.endsWith(".localhost")) return false;
            if (norm.equals("0.0.0.0") || norm.startsWith("0.") || norm.equals("::") || norm.equals("::1")) return false;
            if (norm.startsWith("127.")) return false;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 判断模型地址是否位于局域网或 Tailnet 内网（此类自建服务允许免 API Key）。 */
    static boolean isPrivateOrTailnetAgentHost(String raw) {
        if (!looksLikeAgentBaseUrl(raw)) return false;
        try {
            String host = normalizeAgentHost(new URI(raw.trim()).getHost());
            if (host.isEmpty()) return false;
            if (!host.contains(".") || host.endsWith(".ts.net") || host.endsWith(".local")) return true;
            String[] parts = host.split("\\.");
            if (parts.length == 4) {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 10) return true;
                if (a == 172 && b >= 16 && b <= 31) return true;
                if (a == 192 && b == 168) return true;
                if (a == 100 && b >= 64 && b <= 127) return true;
                if (a == 169 && b == 254) return true;
            }
            return host.startsWith("fd7a:115c:a1e0:") || host.startsWith("fc") || host.startsWith("fd");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String normalizeAgentHost(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }

    /**
     * Whether url points at the same host as ownUrl (DroidPod's own server).
     * The pages there (consent and script approvals) act for
     * the phone's owner, so an agent may never open them in the phone's own
     * browser, where a remembered owner session could approve its own
     * requests. Read leniently, the way a browser would: tabs and line breaks
     * dropped, backslashes taken as slashes, user info, port, case, a
     * trailing dot and %-escapes in the host ignored.
     */
    static boolean isOwnHost(String url, String ownUrl) {
        String own = hostOf(ownUrl);
        if (own.isEmpty()) return false;
        return own.equals(hostOf(url));
    }

    /** The host part of a URL as a browser reads it, lower case, or "" when there is none. */
    static String hostOf(String url) {
        if (url == null) return "";
        StringBuilder sb = new StringBuilder(url.length());
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') continue;
            sb.append(c == '\\' ? '/' : c);
        }
        String s = sb.toString().trim();
        int scheme = s.indexOf("://");
        String rest;
        if (scheme >= 0) {
            rest = s.substring(scheme + 3);
        } else if (s.startsWith("//")) {
            rest = s.substring(2);
        } else if (s.indexOf(':') >= 0 && s.indexOf(':') < firstOf(s, "/?#")) {
            // scheme:opaque (mailto:, a deep link without //): no host part.
            int colon = s.indexOf(':');
            String after = s.substring(colon + 1);
            if (!after.isEmpty() && Character.isDigit(after.charAt(0))) rest = s; // host:port
            else return "";
        } else {
            rest = s;
        }
        while (rest.startsWith("/")) rest = rest.substring(1);
        String authority = rest.substring(0, firstOf(rest, "/?#"));
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        String host;
        if (authority.startsWith("[")) {
            int end = authority.indexOf(']');
            host = end < 0 ? authority : authority.substring(0, end + 1);
        } else {
            int colon = authority.indexOf(':');
            host = colon < 0 ? authority : authority.substring(0, colon);
        }
        host = percentDecode(host).toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host;
    }

    private static int firstOf(String s, String chars) {
        int best = s.length();
        for (int i = 0; i < chars.length(); i++) {
            int k = s.indexOf(chars.charAt(i));
            if (k >= 0 && k < best) best = k;
        }
        return best;
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    sb.append((char) (hi * 16 + lo));
                    i += 2;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
