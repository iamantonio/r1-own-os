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
import java.util.concurrent.TimeUnit;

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
    private volatile Thread txThread;

    /** We ping when idle this often; any server answers with a pong. */
    private static final long PING_INTERVAL_MS = 20_000L;
    /** No byte from the server for this long means the connection is dead (half-open). */
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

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
        Thread tx = txThread;
        if (tx != null) tx.interrupt();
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
            // Also bound the TLS and HTTP upgrade: a server that accepts TCP but
            // stalls the handshake would otherwise block this loop forever.
            raw.setSoTimeout(READ_TIMEOUT_MS);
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
            String accept = null;
            while (true) {
                String hdr = readHttpLine(in);
                if (hdr == null || hdr.isEmpty()) break;
                int colon = hdr.indexOf(':');
                if (colon > 0 && hdr.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) {
                    accept = hdr.substring(colon + 1).trim();
                }
            }
            if (!expectedAccept(key).equals(accept)) {
                throw new IOException("WS handshake: bad Sec-WebSocket-Accept");
            }

            // Detect half-open connections: we ping when idle, so silence this
            // long means the link is gone and the caller should reconnect.
            socket.setSoTimeout(READ_TIMEOUT_MS);

            open = true;
            Thread tx = new Thread(() -> {
                while (open && running) {
                    try {
                        OutFrame frame = sendQueue.poll(PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
                        if (!open || !running) break;
                        if (frame == null) {
                            sendFrame(0x9, new byte[0]); // idle keepalive ping
                        } else {
                            sendFrame(frame.opcode, frame.payload);
                        }
                    } catch (InterruptedException ie) {
                        break;
                    } catch (IOException e) {
                        close();
                        break;
                    }
                }
            }, "r1-ws-tx");
            tx.setDaemon(true);
            txThread = tx;
            tx.start();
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
                    if (payload.length >= 2) {
                        int code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                        String msg = payload.length > 2
                                ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8)
                                : "";
                        reason = msg.isEmpty() ? ("remote_close:" + code) : ("remote_close:" + code + ":" + msg);
                    } else {
                        reason = "remote_close";
                    }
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
                    if (frag.size() + payload.length > MAX_MESSAGE_BYTES) {
                        throw new IOException("Message too large");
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
            Thread tx = txThread;
            if (tx != null) tx.interrupt(); // don't leave the sender blocked per reconnect
            try { if (socket != null) socket.close(); } catch (Exception ignored) { }
            listener.onClosed(reason);
        }
    }

    private static String expectedAccept(String key) {
        try {
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return Base64.encodeToString(d, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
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
