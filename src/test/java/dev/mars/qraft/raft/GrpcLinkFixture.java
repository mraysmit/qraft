/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mars.qraft.raft;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Test fixture for a single real gRPC link on loopback. Tests can hold just the replies until
 * a second link settles a write, or discard traffic on existing connections until gRPC reconnects.
 * Bytes pass unchanged, including the HTTP/2 handshake and control frames.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
final class GrpcLinkFixture implements AutoCloseable {
    private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final int targetPort;
    private final List<ConnectionFixture> connections = new ArrayList<>();
    private final ExecutorService pumps = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch replyArrived = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean delaying;
    private volatile IOException acceptFailure;

    GrpcLinkFixture(int targetPort) throws IOException {
        this.targetPort = targetPort;
        pumps.execute(this::accept);
    }

    int port() {
        return listener.getLocalPort();
    }

    synchronized int connectionsAccepted() {
        return connections.size();
    }

    synchronized void silenceOpenConnections() {
        connections.forEach(connection -> connection.silenced = true);
    }

    void holdReplies() {
        delaying = true;
    }

    void awaitHeldReply() throws InterruptedException {
        if (!replyArrived.await(5, TimeUnit.SECONDS)) throw new AssertionError("No reply reached the relay");
    }

    void releaseReplies() {
        release.countDown();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                try {
                    connect(client);
                } catch (IOException failure) {
                    client.close();
                    throw failure;
                }
            } catch (IOException failure) {
                if (!listener.isClosed()) acceptFailure = failure;
                return;
            }
        }
    }

    private synchronized void connect(Socket client) throws IOException {
        if (listener.isClosed()) {
            client.close();
            return;
        }
        Socket target = new Socket(listener.getInetAddress(), targetPort);
        var connection = new ConnectionFixture(client, target);
        connections.add(connection);
        pumps.execute(() -> connection.relay(client, target));
        pumps.execute(() -> connection.relay(target, client));
    }

    @Override
    public void close() throws IOException {
        releaseReplies();
        try {
            synchronized (this) {
                listener.close();
                for (ConnectionFixture connection : connections) connection.close();
            }
        } finally {
            pumps.shutdownNow();
            pumps.close();
        }
        if (acceptFailure != null) throw acceptFailure;
    }

    private final class ConnectionFixture {
        private final Socket client;
        private final Socket target;
        private volatile boolean silenced;

        ConnectionFixture(Socket client, Socket target) {
            this.client = client;
            this.target = target;
        }

        void relay(Socket from, Socket to) {
            byte[] buffer = new byte[16 * 1024];
            try (InputStream in = from.getInputStream()) {
                OutputStream out = to.getOutputStream();
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (silenced) continue;
                    if (from == target && delaying) {
                        replyArrived.countDown();
                        release.await();
                    }
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException closed) {
                // The relay, gRPC or its peer closed the connection.
            }
        }

        void close() throws IOException {
            try {
                client.close();
            } finally {
                target.close();
            }
        }
    }
}
