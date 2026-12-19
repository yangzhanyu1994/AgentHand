package me.hyunseob.droidpod.calls;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal RFC 6455 client for WSS text frames (no external deps). */
public final class SimpleWebSocket implements AutoCloseable {
    public interface Listener {
        void onOpen();

        void onText(String message);

        void onClosed(int code, String reason);

        void onFailure(Exception error);
    }

    private final URI uri;
    private final Map<String, String> headers;
    private final Listener listener;
    private SSLSocket socket;
    private InputStream in;
    private OutputStream out;
    private Thread reader;
    private volatile boolean open;

    public SimpleWebSocket(URI uri, Map<String, String> headers, Listener listener) {
        this.uri = uri;
        this.headers = headers;
        this.listener = listener;
    }

    public void connect(int timeoutMs) throws IOException {
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 443;
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) factory.createSocket(host, port);
        socket.setSoTimeout(timeoutMs);
        socket.startHandshake();
        in = new BufferedInputStream(socket.getInputStream());
        out = new BufferedOutputStream(socket.getOutputStream());
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        String secKey = Base64.encodeToString(key, Base64.NO_WRAP);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(secKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");
        byte[] reqBytes = req.toString().getBytes(StandardCharsets.US_ASCII);
        out.write(reqBytes);
        out.flush();
        String status = readLineAscii();
        if (status == null || !status.contains(" 101")) {
            throw new IOException("handshake " + status);
        }
        String accept = null;
        while (true) {
            String line = readLineAscii();
            if (line == null || line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) {
                accept = line.substring(colon + 1).trim();
            }
        }
        String expect;
        try {
            expect = acceptKey(secKey);
        } catch (Exception e) {
            throw new IOException("websocket accept", e);
        }
        if (accept == null || !expect.equals(accept)) {
            throw new IOException("bad websocket accept");
        }
        // 握手成功后清除读超时，避免通话静默期间触发 12s SocketTimeoutException 断连
        socket.setSoTimeout(0);
        open = true;
        listener.onOpen();
        reader = new Thread(this::readLoop, "volc-wss-read");
        reader.setDaemon(true);
        reader.start();
    }

    public synchronized boolean sendText(String text) {
        if (!open) return false;
        try {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            writeFrame((byte) 0x81, payload, true);
            return true;
        } catch (IOException e) {
            fail(e);
            return false;
        }
    }

    private synchronized void sendPong(byte[] payload) {
        if (!open) return;
        try {
            writeFrame((byte) 0x8a, payload != null ? payload : new byte[0], true);
        } catch (IOException e) {
            fail(e);
        }
    }

  public synchronized void close(int code, String reason) {
        if (!open) return;
        open = false;
        try {
            byte[] payload;
            if (reason == null) reason = "";
            payload = new byte[2 + reason.getBytes(StandardCharsets.UTF_8).length];
            payload[0] = (byte) ((code >> 8) & 0xff);
            payload[1] = (byte) (code & 0xff);
            byte[] rs = reason.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(rs, 0, payload, 2, rs.length);
            writeFrame((byte) 0x88, payload, true);
        } catch (IOException ignored) {
        }
        closeSocket();
        listener.onClosed(code, reason);
    }

    @Override
    public void close() {
        close(1000, "");
    }

    private void readLoop() {
        java.io.ByteArrayOutputStream textFrag = null;
        final int maxTextBytes = VolcRealtimeProtocol.MAX_FRAME_CHARS * 4;
        try {
            while (open) {
                int b = in.read();
                if (b < 0) break;
                boolean fin = (b & 0x80) != 0;
                int opcode = b & 0x0f;
                b = in.read();
                if (b < 0) break;
                boolean masked = (b & 0x80) != 0;
                long len = b & 0x7f;
                if (len == 126) {
                    len = ((in.read() & 0xff) << 8) | (in.read() & 0xff);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xff);
                }
                if (len < 0 || len > maxTextBytes) {
                    throw new IOException("frame too large: " + len);
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask);
                }
                byte[] data = new byte[(int) len];
                readFully(data);
                if (masked && mask != null) {
                    for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
                }
                if (opcode == 0x8) {
                    int code = data.length >= 2 ? ((data[0] & 0xff) << 8) | (data[1] & 0xff) : 1000;
                    String reason = data.length > 2 ? new String(data, 2, data.length - 2, StandardCharsets.UTF_8) : "";
                    open = false;
                    closeSocket();
                    listener.onClosed(code, reason);
                    return;
                }
                if (opcode == 0x9) {
                    sendPong(data);
                    continue;
                }
                if (opcode == 0xA) {
                    continue;
                }
                if (opcode == 0x1) {
                    if (fin) {
                        textFrag = null;
                        listener.onText(new String(data, StandardCharsets.UTF_8));
                    } else {
                        textFrag = new java.io.ByteArrayOutputStream(data.length * 2);
                        textFrag.write(data);
                    }
                } else if (opcode == 0x0 && textFrag != null) {
                    if (textFrag.size() + data.length > maxTextBytes) {
                        textFrag = null;
                        throw new IOException("fragmented text too large");
                    }
                    textFrag.write(data);
                    if (fin) {
                        String full = new String(textFrag.toByteArray(), StandardCharsets.UTF_8);
                        textFrag = null;
                        listener.onText(full);
                    }
                }
            }
            if (open) {
                open = false;
                closeSocket();
                listener.onClosed(1006, "");
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void writeFrame(byte opcode, byte[] payload, boolean mask) throws IOException {
        out.write(opcode);
        int len = payload.length;
        if (mask) {
            if (len < 126) {
                out.write(0x80 | len);
            } else if (len <= 0xffff) {
                out.write(0x80 | 126);
                out.write((len >> 8) & 0xff);
                out.write(len & 0xff);
            } else {
                out.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) out.write((int) ((len >> (8 * i)) & 0xff));
            }
            byte[] masking = new byte[4];
            new SecureRandom().nextBytes(masking);
            out.write(masking);
            for (int i = 0; i < len; i++) out.write(payload[i] ^ masking[i % 4]);
        } else {
            if (len < 126) out.write(len);
            else if (len <= 0xffff) {
                out.write(126);
                out.write((len >> 8) & 0xff);
                out.write(len & 0xff);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) out.write((int) ((len >> (8 * i)) & 0xff));
            }
            out.write(payload);
        }
        out.flush();
    }

    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("eof");
            off += n;
        }
    }

    private String readLineAscii() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        return sb.length() == 0 && c < 0 ? null : sb.toString();
    }

    private void fail(Exception e) {
        if (!open) return;
        open = false;
        closeSocket();
        listener.onFailure(e);
    }

    private void closeSocket() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }

    private static String acceptKey(String secKey) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update((secKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        return Base64.encodeToString(md.digest(), Base64.NO_WRAP);
    }
}