package io.terrakube.api.plugin.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Minimal HTTP/1.1 server for wire-level tests: records each request exactly as it arrived (head
 * and body, including chunked framing) and answers it in one of a few fixed ways, some of which
 * stall on purpose. WireMock normalises framing and cannot stop after the response headers.
 */
public final class RawHttpTestServer implements AutoCloseable {

    public enum Response {
        /** 200 with an empty body. */
        OK_EMPTY,
        /** Reads the request and never answers. */
        NONE,
        /** Sends 200 headers announcing a 10-byte body and never sends it. */
        HEADERS_WITHOUT_BODY,
        /** Sends 200 headers announcing a 10-byte body, then 2 bytes, then stalls. */
        PARTIAL_BODY,
        /** Sends 404 headers announcing a 10-byte body and never sends it. */
        ERROR_HEADERS_WITHOUT_BODY
    }

    private final ServerSocket serverSocket;
    private final Response response;
    private final BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final CountDownLatch closed = new CountDownLatch(1);

    private RawHttpTestServer(Response response) throws IOException {
        this.response = response;
        this.serverSocket = new ServerSocket(0, 100, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(this::acceptLoop, "raw-http-test-server");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public static RawHttpTestServer start(Response response) throws IOException {
        return new RawHttpTestServer(response);
    }

    public String url(String path) {
        return "http://127.0.0.1:" + serverSocket.getLocalPort() + path;
    }

    /** The next request as received, with CRLF line endings preserved. */
    public String takeRequest() throws InterruptedException {
        String request = requests.poll(10, TimeUnit.SECONDS);
        if (request == null) {
            throw new AssertionError("no request received");
        }
        return request;
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                sockets.add(socket);
                Thread handler = new Thread(() -> handle(socket), "raw-http-test-connection");
                handler.setDaemon(true);
                handler.start();
            } catch (IOException _) {
                return;
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            requests.add(readRequest(socket.getInputStream()));
            OutputStream out = socket.getOutputStream();
            switch (response) {
                case OK_EMPTY -> out.write(lines("HTTP/1.1 200 OK", "Content-Length: 0", "Connection: close", "", ""));
                case NONE -> {
                    // The request has been read; never answer it.
                }
                case HEADERS_WITHOUT_BODY -> out.write(lines("HTTP/1.1 200 OK", "Content-Type: text/plain",
                        "Content-Length: 10", "", ""));
                case PARTIAL_BODY -> out.write(lines("HTTP/1.1 200 OK", "Content-Type: text/plain",
                        "Content-Length: 10", "", "ab"));
                case ERROR_HEADERS_WITHOUT_BODY -> out.write(lines("HTTP/1.1 404 Not Found", "Content-Type: text/plain",
                        "Content-Length: 10", "", ""));
            }
            out.flush();
            if (response != Response.OK_EMPTY) {
                closed.await();
            }
        } catch (IOException | InterruptedException _) {
            // connection dropped by the client or the server closed
        }
    }

    /** The lines joined with CRLF, as ASCII bytes. */
    private static byte[] lines(String... lines) {
        return String.join("\r\n", lines).getBytes(StandardCharsets.US_ASCII);
    }

    private static String readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        String head = readUntil(in, raw, "\r\n\r\n");
        String lowerHead = head.toLowerCase(Locale.ROOT);
        if (lowerHead.contains("\r\ntransfer-encoding: chunked")) {
            readUntil(in, raw, "0\r\n\r\n");
        } else {
            int contentLength = contentLength(lowerHead);
            for (int i = 0; i < contentLength; i++) {
                int b = in.read();
                if (b == -1) {
                    break;
                }
                raw.write(b);
            }
        }
        return raw.toString(StandardCharsets.UTF_8);
    }

    private static String readUntil(InputStream in, ByteArrayOutputStream raw, String terminator) throws IOException {
        int b;
        while ((b = in.read()) != -1) {
            raw.write(b);
            if (raw.toString(StandardCharsets.ISO_8859_1).endsWith(terminator)) {
                break;
            }
        }
        return raw.toString(StandardCharsets.ISO_8859_1);
    }

    private static int contentLength(String lowerHead) {
        for (String line : lowerHead.split("\r\n")) {
            if (line.startsWith("content-length:")) {
                return Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        return 0;
    }

    @Override
    public void close() throws IOException {
        closed.countDown();
        serverSocket.close();
        for (Socket socket : sockets) {
            socket.close();
        }
    }
}
