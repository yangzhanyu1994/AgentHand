package me.hyunseob.droidpod.calls;

import java.util.Base64;

/** Volcengine Seeduplex realtime dialogue JSON + Base64 PCM frames. JVM-safe (no android.*). */
public final class VolcRealtimeProtocol {
    private VolcRealtimeProtocol() {}

    public static final String ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue";
    public static final String RESOURCE = "volc.speech.dialog";
    public static final String LEGACY_APP_KEY = "PlgvMymc7f3tQnJ6";
    public static final String MODEL = "1.2.6.1";
    public static final int INPUT_RATE = 16_000;
    public static final int OUTPUT_RATE = 24_000;
    public static final int CHUNK_BYTES = 640;
    public static final int MAX_INPUT_BYTES = 5 * CHUNK_BYTES;
    public static final int MAX_FRAME_CHARS = 72 * 1024;
    private static final int MAX_OUTPUT_BYTES = OUTPUT_RATE * 2;

    public static final String SESSION_CREATED = "session.created";
    public static final String SESSION_CLOSED = "session.closed";
    public static final String INPUT_AUDIO_COMMITTED = "input_audio_buffer.committed";
    public static final String USER_STARTED = "conversation.item.input_audio_transcription.started";
    public static final String USER_DELTA = "conversation.item.input_audio_transcription.delta";
    public static final String USER_COMPLETED = "conversation.item.input_audio_transcription.completed";
    public static final String USER_FAILED = "conversation.item.input_audio_transcription.failed";
    public static final String TEXT_DELTA = "response.output_text.delta";
    public static final String TEXT_DONE = "response.output_text.done";
    public static final String OUTPUT_AUDIO_TRANSCRIPT_DELTA = "response.output_audio_transcript.delta";
    public static final String OUTPUT_AUDIO_TRANSCRIPT_DONE = "response.output_audio_transcript.done";
    public static final String AUDIO_STARTED = "response.output_audio.started";
    public static final String AUDIO_DELTA = "response.output_audio.delta";
    public static final String AUDIO_DONE = "response.output_audio.done";
    public static final String CANCELED = "response.canceled";
    public static final String ERROR = "error";
    public static final String RESPONSE_DONE = "response.done";

    public static final class Frame {
        public final String type;
        public final String delta;
        public final String transcript;
        public final String text;
        public final Long errorCode;

        Frame(String type, String delta, String transcript, String text, Long errorCode) {
            this.type = type;
            this.delta = delta;
            this.transcript = transcript;
            this.text = text;
            this.errorCode = errorCode;
        }
    }

    public static String create(String eventId, String systemPrompt, String speaker) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"type\":\"session.create\",\"event_id\":").append(jsonString(eventId));
        sb.append(",\"session\":{\"model\":").append(jsonString(MODEL));
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            sb.append(",\"instructions\":").append(jsonString(systemPrompt));
        }
        sb.append(",\"audio\":{\"input\":{\"format\":{\"type\":\"pcm\",\"rate\":").append(INPUT_RATE);
        sb.append("}},\"output\":{\"format\":{\"type\":\"pcm_s16le\",\"rate\":").append(OUTPUT_RATE);
        sb.append("},\"voice\":").append(jsonString(speaker)).append("}}}}");
        return sb.toString();
    }

    public static String audio(String eventId, byte[] bytes, int count) {
        byte[] slice = bytes;
        if (bytes.length != count) {
            slice = new byte[count];
            System.arraycopy(bytes, 0, slice, 0, count);
        }
        return "{\"type\":\"input_audio_buffer.append\",\"event_id\":" + jsonString(eventId)
                + ",\"audio\":" + jsonString(Base64.getEncoder().encodeToString(slice)) + "}";
    }

    public static String greeting(String eventId, String text) {
        return "{\"type\":\"speech_text_buffer.commit\",\"event_id\":" + jsonString(eventId)
                + ",\"text\":" + jsonString(text) + "}";
    }

    public static String mute(String eventId, boolean muted) {
        String type = muted ? "input_audio_mute.commit" : "input_audio_unmute.commit";
        return "{\"type\":" + jsonString(type) + ",\"event_id\":" + jsonString(eventId) + "}";
    }

    public static String close(String eventId) {
        return "{\"type\":\"session.close\",\"event_id\":" + jsonString(eventId) + "}";
    }

    public static Frame parse(String text) {
        if (text == null || text.length() > MAX_FRAME_CHARS) return null;
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null;
        String type = jsonField(trimmed, "type");
        if (type == null || type.isEmpty()) return null;
        return new Frame(type, jsonField(trimmed, "delta"), jsonField(trimmed, "transcript"),
                jsonField(trimmed, "text"), errorCode(trimmed));
    }

    public static byte[] pcm(Frame frame) {
        if (frame == null || frame.delta == null) return null;
        String base64 = frame.delta;
        if (base64.length() > ((MAX_OUTPUT_BYTES + 2) / 3) * 4) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(base64);
            if (decoded.length > MAX_OUTPUT_BYTES || decoded.length % 2 != 0) return null;
            return decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String jsonString(String s) {
        if (s == null) s = "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        b.append('"');
        return b.toString();
    }

    /** First string value for key, including nested objects (error.code lives under error). */
    static String jsonField(String json, String key) {
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int at = json.indexOf(needle, from);
            if (at < 0) return null;
            int colon = json.indexOf(':', at + needle.length());
            if (colon < 0) return null;
            int i = colon + 1;
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
            if (i >= json.length()) return null;
            if (json.charAt(i) == '"') {
                return readJsonString(json, i);
            }
            from = at + needle.length();
        }
    }

    static Long jsonNumberField(String json, String key) {
        String needle = "\"" + key + "\"";
        int at = json.indexOf(needle);
        if (at < 0) return null;
        int colon = json.indexOf(':', at + needle.length());
        if (colon < 0) return null;
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        int start = i;
        if (i < json.length() && json.charAt(i) == '"') {
            String s = readJsonString(json, i);
            return parseLong(s);
        }
        while (i < json.length() && (Character.isDigit(json.charAt(i)) || json.charAt(i) == '-')) i++;
        if (i == start) return null;
        return parseLong(json.substring(start, i));
    }


    private static String readJsonString(String json, int quoteAt) {
        StringBuilder b = new StringBuilder();
        for (int i = quoteAt + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') return b.toString();
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case '"':
                    case '\\':
                    case '/': b.append(n); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            try {
                                b.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                return null;
                            }
                        }
                        break;
                    default: b.append(n);
                }
            } else {
                b.append(c);
            }
        }
        return null;
    }

    static Long errorCode(String json) {
        Long c = jsonNumberField(json, "code");
        if (c != null) return c;
        return jsonNumberField(json, "status_code");
    }

    private static Long parseLong(String s) {
        if (s == null) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 从 SimpleWebSocket 握手异常信息（如 "handshake HTTP/1.1 401 Unauthorized"）中提取 HTTP 状态码。 */
    public static Long parseHandshakeHttpStatus(String message) {
        if (message == null || message.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("HTTP/[0-9.]+\\s+([1-5][0-9]{2})\\b")
                .matcher(message);
        if (!m.find()) return null;
        return parseLong(m.group(1));
    }
}
