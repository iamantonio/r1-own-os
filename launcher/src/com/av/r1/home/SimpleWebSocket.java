package com.av.r1.home;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal, dependency-free RFC 6455 WebSocket client supporting ws:// and wss://
 * with arbitrary payload sizes, masking, fragmentation, and ping/pong.
 */
public final class SimpleWebSocket {
    public interface Listener {
        void onOpen();
        void onMessage(String text);
        default void onBinaryMessage(byte[] data) { }
        void onClosed(String reason);
    }

    private static final class OutFrame {
        final int opcode;
        final byte[] payload;
        OutFrame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private final URI uri;
    private final Map<String, String> headers;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();
    private final LinkedBlockingQueue<OutFrame> sendQueue = new LinkedBlockingQueue<>();

    private volatile boolean running = false;
    private volatile boolean open = false;
    private Socket socket;
    private OutputStream out;

    public SimpleWebSocket(String url, Map<String, String> headers, Listener listener) {
        this.uri = URI.create(url);
        this.headers = headers;
        this.listener = listener;
    }

    public boolean isOpen() {
        return open && running;
    }

    public void connect() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::runLoop, "r1-ws");
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        running = false;
        open = false;
        sendQueue.clear();
        Thread closer = new Thread(() -> {
            try { if (out != null) sendFrame(0x8, new byte[0]); } catch (Exception ignored) { }
            try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        }, "r1-ws-close");
        closer.setDaemon(true);
        closer.start();
    }

    public boolean sendText(String text) {
        if (!open || text == null) return false;
        return sendQueue.offer(new OutFrame(0x1, text.getBytes(StandardCharsets.UTF_8)));
    }

    public boolean sendBinary(byte[] data) {
        if (!open || data == null) return false;
        return sendQueue.offer(new OutFrame(0x2, data));
    }

    private void runLoop() {
        String reason = "closed";
        try {
            boolean tls = "wss".equalsIgnoreCase(uri.getScheme());
            int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
            String host = uri.getHost();
            String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), 6000);
            raw.setTcpNoDelay(true);
            if (tls) {
                SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) sf.createSocket(raw, host, port, true);
                // Android's SSLSocketFactory checks the chain but not the hostname,
                // so any valid certificate for any domain would be accepted.
                javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                socket = ssl;
            } else {
                socket = raw;
            }

            out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16384));

            byte[] nonce = new byte[16];
            rng.nextBytes(nonce);
            String key = Base64.encodeToString(nonce, Base64.NO_WRAP);

            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(":").append(port).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            req.append("\r\n");
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String status = readHttpLine(in);
            if (status == null || !status.contains(" 101 ")) {
                throw new IOException("WS handshake rejected: " + status);
            }
            while (true) {
                String hdr = readHttpLine(in);
                if (hdr == null || hdr.isEmpty()) break;
            }

            open = true;
            Thread txThread = new Thread(() -> {
                while (open && running) {
                    try {
                        OutFrame frame = sendQueue.take();
                        if (!open || !running) break;
                        sendFrame(frame.opcode, frame.payload);
                    } catch (InterruptedException ie) {
                        break;
                    } catch (IOException e) {
                        close();
                        break;
                    }
                }
            }, "r1-ws-tx");
            txThread.setDaemon(true);
            txThread.start();
            listener.onOpen();

            ByteArrayOutputStream frag = new ByteArrayOutputStream();
            int fragOpcode = 0x1;
            while (running) {
                int b0 = in.readUnsignedByte();
                int b1 = in.readUnsignedByte();
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = in.readUnsignedShort();
                } else if (len == 127) {
                    len = in.readLong();
                }
                if (len < 0 || len > 16 * 1024 * 1024) {
                    throw new IOException("Frame too large: " + len);
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    in.readFully(mask);
                }
                byte[] payload = new byte[(int) len];
                in.readFully(payload);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i & 3];
                    }
                }

                if (opcode == 0x8) {
                    reason = "remote_close";
                    break;
                } else if (opcode == 0x9) {
                    sendFrame(0xA, payload);
                } else if (opcode == 0xA) {
                    // pong
                } else if (opcode == 0x1 || opcode == 0x2 || opcode == 0x0) {
                    if (opcode != 0x0) {
                        fragOpcode = opcode;
                        frag.reset();
                    }
                    frag.write(payload);
                    if (fin) {
                        byte[] bytes = frag.toByteArray();
                        frag.reset();
                        if (fragOpcode == 0x2) {
                            listener.onBinaryMessage(bytes);
                        } else {
                            listener.onMessage(new String(bytes, StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        } catch (Exception e) {
            reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        } finally {
            open = false;
            running = false;
            try { if (socket != null) socket.close(); } catch (Exception ignored) { }
            listener.onClosed(reason);
        }
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            if (out == null) throw new IOException("socket closed");
            ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
            frame.write(0x80 | (opcode & 0x0F));
            int len = payload.length;
            if (len < 126) {
                frame.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                frame.write(0x80 | 126);
                frame.write((len >> 8) & 0xFF);
                frame.write(len & 0xFF);
            } else {
                frame.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) {
                    frame.write((int) (((long) len >> (i * 8)) & 0xFF));
                }
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            frame.write(mask);
            for (int i = 0; i < len; i++) {
                frame.write(payload[i] ^ mask[i & 3]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }
    }

    private static String readHttpLine(DataInputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int c = in.read();
            if (c == -1) return null;
            if (prev == '\r' && c == '\n') {
                byte[] b = baos.toByteArray();
                return new String(b, 0, Math.max(0, b.length - 1), StandardCharsets.US_ASCII);
            }
            baos.write(c);
            prev = c;
            if (baos.size() > 8192) throw new IOException("HTTP line too long");
        }
    }
}
