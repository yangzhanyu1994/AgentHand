package me.hyunseob.droidpod.calls;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** API key or AppID + AccessKey for Volcengine realtime. Never log field values. */
public final class VolcRealtimeCredentials {
    private final String apiKey;
    private final String appId;
    private final String accessKey;
    private final boolean usesApiKey;

    public VolcRealtimeCredentials(String apiKey, String appId, String accessKey) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.appId = appId == null ? "" : appId.trim();
        this.accessKey = accessKey == null ? "" : accessKey.trim();
        this.usesApiKey = !this.apiKey.isEmpty();
    }

    public boolean valid() {
        if (usesApiKey) return isHeaderValue(apiKey);
        return isHeaderValue(appId) && isHeaderValue(accessKey);
    }

    public Map<String, String> headers() {
        if (!valid()) throw new IllegalStateException("auth");
        Map<String, String> h = new HashMap<>();
        if (usesApiKey) {
            h.put("X-Api-Key", apiKey);
        } else {
            h.put("X-Api-App-Id", appId);
            h.put("X-Api-Access-Key", accessKey);
            h.put("X-Api-Resource-Id", "volc.speech.dialog");
            h.put("X-Api-App-Key", "PlgvMymc7f3tQnJ6");
            h.put("X-Api-Request-Id", UUID.randomUUID().toString());
        }
        return h;
    }

    public static boolean isHeaderValue(String value) {
        if (value == null || value.isEmpty() || value.length() > 1024) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '!' || c > '~') return false;
        }
        return true;
    }

    @Override
    public String toString() {
        return "VolcRealtimeCredentials(redacted)";
    }
}