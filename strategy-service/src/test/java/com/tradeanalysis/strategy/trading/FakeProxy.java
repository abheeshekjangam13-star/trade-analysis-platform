package com.tradeanalysis.strategy.trading;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A local stand-in for an egress proxy: records each request line and answers with a fixed response. */
class FakeProxy implements Closeable {

    final List<String> requestLines = new CopyOnWriteArrayList<>();
    private final ServerSocket server;
    private volatile String response;

    FakeProxy(String response) throws IOException {
        this.response = response;
        this.server = new ServerSocket(0);
        Thread t = new Thread(this::serve, "fake-proxy");
        t.setDaemon(true);
        t.start();
    }

    int port() { return server.getLocalPort(); }

    void respond(String response) { this.response = response; }

    private void serve() {
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                String first = in.readLine();
                if (first != null) requestLines.add(first);
                for (String l = in.readLine(); l != null && !l.isEmpty(); l = in.readLine()) { /* headers */ }
                OutputStream out = s.getOutputStream();
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException e) {
                if (server.isClosed()) return;
            }
        }
    }

    @Override public void close() throws IOException { server.close(); }

    static final String JSON_OK = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"via\":\"B\"}";
    static final String TUNNEL_OK = "HTTP/1.1 200 Connection established\r\n\r\n";
    static final String FORBIDDEN = "HTTP/1.1 403 Filtered\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
}
