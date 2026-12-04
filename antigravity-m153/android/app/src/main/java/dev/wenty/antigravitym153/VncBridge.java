package dev.wenty.antigravitym153;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class VncBridge extends WebSocketServer {
    private final int vncPort;
    private final Map<WebSocket, Socket> sockets = new ConcurrentHashMap<>();

    VncBridge(int webSocketPort, int vncPort) {
        super(new InetSocketAddress("127.0.0.1", webSocketPort));
        this.vncPort = vncPort;
        setReuseAddr(true);
        setConnectionLostTimeout(0);
    }

    @Override public void onOpen(WebSocket connection, ClientHandshake handshake) {
        try {
            Socket socket = new Socket("127.0.0.1", vncPort);
            socket.setTcpNoDelay(true);
            sockets.put(connection, socket);
            Thread reader = new Thread(() -> relayVncToWebSocket(connection, socket), "vnc-tcp-relay");
            reader.setDaemon(true);
            reader.start();
        } catch (Exception e) {
            connection.close(1011, "VNC server is not ready");
        }
    }

    @Override public void onMessage(WebSocket connection, ByteBuffer message) {
        Socket socket = sockets.get(connection);
        if (socket == null) return;
        try {
            OutputStream output = socket.getOutputStream();
            ByteBuffer data = message.duplicate();
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            output.write(bytes);
            output.flush();
        } catch (Exception e) {
            connection.close(1011, "VNC write failed");
        }
    }

    @Override public void onMessage(WebSocket connection, String message) {
        connection.close(1003, "Binary VNC data required");
    }

    @Override public void onClose(WebSocket connection, int code, String reason, boolean remote) {
        closeSocket(connection);
    }

    @Override public void onError(WebSocket connection, Exception error) {
        if (connection != null) closeSocket(connection);
    }

    @Override public void onStart() { }

    @Override public void stop() {
        for (WebSocket connection : sockets.keySet()) closeSocket(connection);
        try { super.stop(); } catch (Exception ignored) { }
    }

    private void relayVncToWebSocket(WebSocket connection, Socket socket) {
        try (InputStream input = socket.getInputStream()) {
            byte[] bytes = new byte[32 * 1024];
            int count;
            while ((count = input.read(bytes)) >= 0) {
                if (count == 0) continue;
                if (!connection.isOpen()) break;
                connection.send(ByteBuffer.wrap(java.util.Arrays.copyOf(bytes, count)));
            }
        } catch (Exception ignored) {
        } finally {
            closeSocket(connection);
            if (connection.isOpen()) connection.close(1000, "VNC session ended");
        }
    }

    private void closeSocket(WebSocket connection) {
        Socket socket = sockets.remove(connection);
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) { }
        }
    }
}
