package io.github.changhwandev.lockset;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stands between a Redisson client and Redis, and forwards every connection until it is cut.
 *
 * Cutting it closes the open connections and refuses new ones. To the client that looks the same
 * as Redis going down, while the other clients in the test still reach Redis directly.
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

    private static void forward(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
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
