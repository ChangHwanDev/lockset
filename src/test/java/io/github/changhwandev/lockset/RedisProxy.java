package io.github.changhwandev.lockset;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stands between a Redisson client and Redis, and forwards every connection until it is cut or
 * stalled. The other clients in the test still reach Redis directly.
 *
 * Cutting it closes the open connections and refuses new ones. To the client that looks like
 * Redis going down.
 *
 * Stalling it keeps the connections open and lets nothing through. To the client that looks like
 * a Redis that has stopped answering, so every command runs into its timeout.
 */
final class RedisProxy implements AutoCloseable {

    private final ServerSocket listener;

    private final String redisHost;

    private final int redisPort;

    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();

    private final ExecutorService threads = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "redis-proxy");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean cut;

    private volatile boolean stalled;

    private RedisProxy(String redisHost, int redisPort) throws IOException {
        this.redisHost = redisHost;
        this.redisPort = redisPort;
        this.listener = new ServerSocket(0);
        this.threads.execute(this::accept);
    }

    /** @param redisAddress the address of the real Redis, for example redis://127.0.0.1:6379 */
    static RedisProxy inFrontOf(String redisAddress) throws IOException {
        URI uri = URI.create(redisAddress);
        return new RedisProxy(uri.getHost(), uri.getPort());
    }

    /** The address a client connects to in order to go through this proxy. */
    String address() {
        return "redis://127.0.0.1:" + this.listener.getLocalPort();
    }

    /** Keeps every connection open and stops passing anything along, in either direction. */
    void stall() {
        this.stalled = true;
    }

    /** Closes every connection and stops accepting new ones. */
    void cut() {
        this.cut = true;
        closeQuietly(this.listener);
        this.connections.forEach(RedisProxy::closeQuietly);
    }

    @Override
    public void close() {
        cut();
        this.threads.shutdownNow();
    }

    private void accept() {
        while (!this.cut) {
            Socket client;
            try {
                client = this.listener.accept();
            }
            catch (IOException ex) {
                // The listener was closed.
                return;
            }
            Socket redis;
            try {
                redis = new Socket(this.redisHost, this.redisPort);
            }
            catch (IOException ex) {
                closeQuietly(client);
                continue;
            }
            this.connections.add(client);
            this.connections.add(redis);
            if (this.cut) {
                // Accepted while the proxy was being cut. It must not outlive the cut.
                closeQuietly(client);
                closeQuietly(redis);
                return;
            }
            this.threads.execute(() -> forward(client, redis));
            this.threads.execute(() -> forward(redis, client));
        }
    }

    private void forward(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (!this.stalled) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
                // While stalled the bytes are dropped, so no command arrives and no answer returns.
            }
        }
        catch (IOException ex) {
            // One side went away.
        }
        finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        }
        catch (Exception ex) {
            // Already closed.
        }
    }
}
