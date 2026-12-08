package io.github.changhwandev.lockset;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;
import io.github.changhwandev.lockset.LockSetExceptions.LockStoreException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.api.options.KeysScanOptions;
import org.redisson.config.Config;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs lockset against a real Redis. Not part of the default test task: run it with
 * ./gradlew integrationTest.
 *
 * Two Redisson clients stand in for two application instances. Every key is created under a
 * prefix that is unique to the run, and each test checks that nothing is left behind.
 */
@Tag("redis")
class LockSetRedisIntegrationTest {

    private static final String ADDRESS = System.getProperty("lockset.redis.address", "redis://127.0.0.1:6379");

    private static final int DATABASE = Integer.getInteger("lockset.redis.database", 0);

    private static final String PREFIX = "lockset-it:" + UUID.randomUUID().toString().substring(0, 8);

    private static RedissonClient instanceA;

    private static RedissonClient instanceB;

    private static LockSetExecutor executorA;

    private static LockSetExecutor executorB;

    @BeforeAll
    static void connect() {
        instanceA = Redisson.create(redisConfig());
        instanceB = Redisson.create(redisConfig());
        executorA = executorOn(instanceA);
        executorB = executorOn(instanceB);
    }

    @AfterAll
    static void disconnect() {
        instanceA.shutdown();
        instanceB.shutdown();
    }

    @AfterEach
    void leavesNoLockBehind() {
        assertThat(instanceA.getKeys().getKeys(KeysScanOptions.defaults().pattern(PREFIX + ":*"))).isEmpty();
    }

    @Test
    void onlyOneCallerAtATimeRunsForTheSameKeys() throws Exception {
        int callers = 16;
        int rounds = 10;
        AtomicInteger stock = new AtomicInteger(callers * rounds);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger mostInsideAtOnce = new AtomicInteger();
        LockSetRequest request = request(Duration.ofSeconds(30), "A", "B");

        List<Throwable> failures = runConcurrently(callers, caller -> {
            LockSetExecutor executor = (caller % 2 == 0 ? executorA : executorB);
            for (int round = 0; round < rounds; round++) {
                executor.execute(request, () -> {
                    mostInsideAtOnce.accumulateAndGet(inside.incrementAndGet(), Math::max);
                    // Read, pause, write. An update is lost if two callers are in here together.
                    int current = stock.get();
                    Thread.sleep(1);
                    stock.set(current - 1);
                    inside.decrementAndGet();
                    return null;
                });
            }
        });

        assertThat(failures).isEmpty();
        assertThat(mostInsideAtOnce).hasValue(1);
        assertThat(stock).hasValue(0);
    }

    @Test
    void setsThatShareOnlyOneKeyExcludeEachOther() throws Throwable {
        Duration shortWait = Duration.ofMillis(300);

        try (Holder holder = Holder.start(executorA, request(Duration.ofSeconds(5), "A", "B"))) {
            // [B, C] shares only B with the held set and must still be refused.
            assertThatThrownBy(() -> executorB.execute(request(shortWait, "B", "C"), () -> "ran"))
                    .isInstanceOfSatisfying(LockSetAcquisitionException.class,
                            ex -> assertThat(ex.getFailedKey()).isEqualTo(key("B")));

            // [C, D] shares nothing with it and runs right away.
            assertThat(executorB.execute(request(shortWait, "C", "D"), () -> "ran")).isEqualTo("ran");
        }

        // Once [A, B] is released, [B, C] goes through.
        assertThat(executorB.execute(request(shortWait, "B", "C"), () -> "ran")).isEqualTo("ran");
    }

    @Test
    void templateWaitsForTheSameKeysHeldByAnotherInstance() throws Throwable {
        LockSetProperties properties = new LockSetProperties();
        LockSetTemplate lockSets = new LockSetTemplate(executorB, new LockSetKeyResolver(PREFIX), properties);
        Duration shortWait = Duration.ofMillis(300);

        try (Holder holder = Holder.start(executorA, request(Duration.ofSeconds(5), "stock:B-2"))) {
            assertThatThrownBy(() -> lockSets.on("stock", List.of("A-1", "B-2")).waitTime(shortWait).call(() -> "ran"))
                    .isInstanceOfSatisfying(LockSetAcquisitionException.class,
                            ex -> assertThat(ex.getFailedKey()).isEqualTo(key("stock:B-2")));
            assertThat(instanceA.getLock(key("stock:A-1")).isLocked()).isFalse();
        }

        assertThat(lockSets.on("stock", List.of("A-1", "B-2")).waitTime(shortWait).call(() -> bothLocked()))
                .isTrue();
    }

    @Test
    void releasesTheKeysAlreadyTakenWhenALaterKeyIsBusy() throws Throwable {
        AtomicBoolean ran = new AtomicBoolean();

        try (Holder holder = Holder.start(executorA, request(Duration.ofSeconds(5), "B"))) {
            // A is free and is taken first. B is busy, so A has to be given back.
            assertThatThrownBy(() -> executorB.execute(request(Duration.ofMillis(300), "A", "B"), () -> {
                ran.set(true);
                return null;
            })).isInstanceOfSatisfying(LockSetAcquisitionException.class,
                    ex -> assertThat(ex.getFailedKey()).isEqualTo(key("B")));

            assertThat(ran).isFalse();
            assertThat(instanceA.getLock(key("A")).isLocked()).isFalse();
            assertThat(instanceA.getLock(key("B")).isLocked()).isTrue();
        }
    }

    @Test
    void callersNamingTheSameKeysInOppositeOrderDoNotDeadlock() throws Exception {
        int rounds = 200;
        AtomicInteger completed = new AtomicInteger();

        List<Throwable> failures = runConcurrently(4, caller -> {
            LockSetExecutor executor = (caller % 2 == 0 ? executorA : executorB);
            // Half of the callers ask for [A, B], the other half for [B, A]. If each took the keys
            // in the order given, they would end up holding one key each and time out.
            LockSetRequest request = (caller % 2 == 0 ? request(Duration.ofSeconds(5), "A", "B")
                    : request(Duration.ofSeconds(5), "B", "A"));
            for (int round = 0; round < rounds; round++) {
                executor.execute(request, completed::incrementAndGet);
            }
        });

        assertThat(failures).isEmpty();
        assertThat(completed).hasValue(4 * rounds);
    }

    @Test
    void annotatedMethodKeepsTheLocksUntilItsTransactionHasCommitted() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(LockSetAutoConfiguration.class))
                .withUserConfiguration(TransactionalConfig.class)
                .withPropertyValues("lockset.key-prefix=" + PREFIX)
                .run(context -> {
                    context.getBean(StockService.class).ship(List.of("B-2", "A-1"));

                    assertThat(context.getBean(Probe.class).observations).containsExactly(
                            "begin locked=true", "work locked=true", "commit locked=true");
                    assertThat(instanceB.getLock(PREFIX + ":stock:A-1").isLocked()).isFalse();
                    assertThat(instanceB.getLock(PREFIX + ":stock:B-2").isLocked()).isFalse();
                });
    }

    @Test
    void renewsTheLocksForAsLongAsTheActionRuns() throws Throwable {
        // Without renewal the lock would expire after the watchdog timeout (1.5s).
        RedissonClient shortWatchdog = Redisson.create(redisConfig().setLockWatchdogTimeout(1500));
        try {
            boolean stillLocked = executorOn(shortWatchdog).execute(request(Duration.ofSeconds(1), "A"), () -> {
                Thread.sleep(4000);
                return instanceB.getLock(key("A")).isLocked();
            });

            assertThat(stillLocked).isTrue();
        }
        finally {
            shortWatchdog.shutdown();
        }
    }

    @Test
    void leaseShorterThanTheActionExpiresBeforeTheActionEnds() throws Throwable {
        LockSetRequest shortLease = new LockSetRequest(List.of(key("A")), Duration.ofSeconds(1),
                Duration.ofMillis(300), false);

        // A known limit, not a feature: the lease runs out while the first caller is still
        // working, so a second caller gets the same key. The first caller still returns normally.
        String result = executorA.execute(shortLease, () -> {
            Thread.sleep(800);
            return executorB.execute(request(Duration.ofMillis(300), "A"), () -> "second caller ran");
        });

        assertThat(result).isEqualTo("second caller ran");
    }

    @Test
    void releasesTheLocksWhenTheActionLeavesTheThreadInterrupted() throws Throwable {
        try {
            executorA.execute(request(Duration.ofSeconds(1), "A", "B"), () -> {
                Thread.currentThread().interrupt();
                return null;
            });
        }
        finally {
            Thread.interrupted();
        }

        assertThat(instanceB.getLock(key("A")).isLocked()).isFalse();
        assertThat(instanceB.getLock(key("B")).isLocked()).isFalse();
    }

    @Test
    void interruptedCallerIsNotMistakenForARedisOutage() {
        LockSetRequest failOpen = new LockSetRequest(List.of(key("A")), Duration.ofSeconds(1), Duration.ZERO, true);
        AtomicBoolean ran = new AtomicBoolean();

        Thread.currentThread().interrupt();
        try {
            // Redis is up. With FAIL_OPEN, treating the interrupt as an outage would run the
            // action without the lock.
            assertThatThrownBy(() -> executorA.execute(failOpen, () -> {
                ran.set(true);
                return null;
            })).isInstanceOf(LockSetAcquisitionException.class).hasCauseInstanceOf(InterruptedException.class);

            assertThat(ran).isFalse();
        }
        finally {
            Thread.interrupted();
        }
    }

    @Test
    void refusesToRunWhenRedisCannotBeReached() throws Exception {
        RedissonClient unreachable = Redisson.create(unreachableRedisConfig());
        try {
            AtomicBoolean ran = new AtomicBoolean();

            assertThatThrownBy(() -> executorOn(unreachable).execute(request(Duration.ofSeconds(1), "A", "B"), () -> {
                ran.set(true);
                return null;
            })).isInstanceOf(LockSetUnavailableException.class).hasCauseInstanceOf(LockStoreException.class);

            assertThat(ran).isFalse();
        }
        finally {
            unreachable.shutdown();
        }
    }

    @Test
    void runsWithoutLocksWhenRedisCannotBeReachedAndThePolicyIsFailOpen() throws Throwable {
        RedissonClient unreachable = Redisson.create(unreachableRedisConfig());
        try {
            LockSetRequest failOpen = new LockSetRequest(List.of(key("A"), key("B")), Duration.ofSeconds(1),
                    Duration.ZERO, true);

            assertThat(executorOn(unreachable).execute(failOpen, () -> "ran")).isEqualTo("ran");
        }
        finally {
            unreachable.shutdown();
        }
    }

    @Test
    void returnsTheResultOfTheActionWhenRedisGoesDownWhileTheLocksAreHeld() throws Throwable {
        try (RedisProxy proxy = RedisProxy.inFrontOf(ADDRESS)) {
            RedissonClient throughProxy = Redisson.create(redisConfigThrough(proxy));
            try {
                String result = executorOn(throughProxy).execute(request(Duration.ofSeconds(1), "A", "B"), () -> {
                    assertThat(instanceB.getLock(key("A")).isLocked()).isTrue();
                    proxy.cut();
                    return "done";
                });

                // The locks could not be released. That is logged, and the caller still gets the result.
                assertThat(result).isEqualTo("done");
            }
            finally {
                throughProxy.shutdown();
            }
        }

        // Nobody renews the locks any more. Redis drops them when they expire, and the next caller
        // gets in.
        assertThat(executorB.execute(request(Duration.ofSeconds(10), "A", "B"), () -> "next caller ran"))
                .isEqualTo("next caller ran");
    }

    @Test
    void refusesToRunWhenRedisGoesDownPartWayThroughTheSet() throws Throwable {
        AtomicBoolean ran = new AtomicBoolean();

        try (RedisProxy proxy = RedisProxy.inFrontOf(ADDRESS)) {
            RedissonClient throughProxy = Redisson.create(redisConfigThrough(proxy));
            try {
                KeyLockClient redisson = new RedissonKeyLockClient(() -> throughProxy);
                // Redis goes down after A has been acquired and before B is asked for.
                KeyLockClient losingRedisAtB = new KeyLockClient() {
                    @Override
                    public boolean tryLock(String key, Duration wait, Duration lease) throws InterruptedException {
                        if (key.equals(key("B"))) {
                            proxy.cut();
                        }
                        return redisson.tryLock(key, wait, lease);
                    }

                    @Override
                    public void unlock(String key) {
                        redisson.unlock(key);
                    }
                };

                assertThatThrownBy(() -> new LockSetExecutor(losingRedisAtB).execute(
                        request(Duration.ofSeconds(1), "A", "B"), () -> {
                            ran.set(true);
                            return null;
                        })).isInstanceOf(LockSetUnavailableException.class).hasCauseInstanceOf(LockStoreException.class);

                assertThat(ran).isFalse();
            }
            finally {
                throughProxy.shutdown();
            }
        }

        // A was taken before Redis went away and could not be given back. It expires on its own.
        assertThat(executorB.execute(request(Duration.ofSeconds(10), "A"), () -> "next caller ran"))
                .isEqualTo("next caller ran");
    }

    @Test
    void aSingleKeyCanBeLockedAndReleasedThroughTheClient() throws Exception {
        KeyLockClient client = new RedissonKeyLockClient(() -> instanceA);

        assertThat(client.tryLock(key("A"), Duration.ofSeconds(1), Duration.ZERO)).isTrue();
        assertThat(instanceB.getLock(key("A")).isLocked()).isTrue();

        client.unlock(key("A"));
        assertThat(instanceB.getLock(key("A")).isLocked()).isFalse();

        // The key is not held any more, so this thread has nothing to release.
        assertThatThrownBy(() -> client.unlock(key("A"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(key("A"));
    }

    @Test
    void anOutageDelaysTheCallerByOneTimeoutHoweverManyKeysAreHeld() throws Throwable {
        String[] names = {"A", "B", "C", "D", "E", "F", "G", "H"};
        long[] stalledAt = new long[1];

        try (RedisProxy proxy = RedisProxy.inFrontOf(ADDRESS)) {
            RedissonClient throughProxy = Redisson.create(redisConfigThrough(proxy));
            try {
                String result = executorOn(throughProxy).execute(request(Duration.ofSeconds(1), names), () -> {
                    // Redis stops answering. Each release now runs into the 500ms response timeout.
                    proxy.stall();
                    stalledAt[0] = System.nanoTime();
                    return "done";
                });
                Duration releasing = Duration.ofNanos(System.nanoTime() - stalledAt[0]);

                assertThat(result).isEqualTo("done");
                // Released one after another, eight keys would take eight timeouts: four seconds.
                assertThat(releasing).isLessThan(Duration.ofSeconds(2));
            }
            finally {
                throughProxy.shutdown();
            }
        }

        // The releases never reached Redis. The locks expire on their own.
        assertThat(executorB.execute(request(Duration.ofSeconds(10), names), () -> "next caller ran"))
                .isEqualTo("next caller ran");
    }

    private static Config redisConfig() {
        Config config = new Config();
        config.useSingleServer().setAddress(ADDRESS).setDatabase(DATABASE);
        return config;
    }

    /** Reaches Redis through the proxy and gives up quickly once the proxy has been cut. */
    private static Config redisConfigThrough(RedisProxy proxy) {
        Config config = new Config();
        // A lock that is no longer renewed expires 1.5s after its last renewal.
        config.setLockWatchdogTimeout(1500);
        config.useSingleServer().setAddress(proxy.address()).setDatabase(DATABASE)
                .setConnectTimeout(500).setTimeout(500).setRetryAttempts(0);
        return config;
    }

    /** Points at a local port that nothing listens on, and gives up quickly. */
    private static Config unreachableRedisConfig() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        Config config = new Config();
        // Connect on first use. Otherwise creating the client itself would fail.
        config.setLazyInitialization(true);
        config.useSingleServer().setAddress("redis://127.0.0.1:" + unusedPort)
                .setConnectTimeout(500).setTimeout(500).setRetryAttempts(0);
        return config;
    }

    private static LockSetExecutor executorOn(RedissonClient redisson) {
        return new LockSetExecutor(new RedissonKeyLockClient(() -> redisson));
    }

    private static String key(String name) {
        return PREFIX + ":" + name;
    }

    private static LockSetRequest request(Duration wait, String... names) {
        return new LockSetRequest(Arrays.stream(names).map(LockSetRedisIntegrationTest::key).toList(), wait,
                Duration.ZERO, false);
    }

    private static boolean bothLocked() {
        return instanceB.getLock(PREFIX + ":stock:A-1").isLocked()
                && instanceB.getLock(PREFIX + ":stock:B-2").isLocked();
    }

    @FunctionalInterface
    private interface Caller {
        void run(int caller) throws Throwable;
    }

    /** Starts every caller at the same moment and returns whatever they threw. */
    private static List<Throwable> runConcurrently(int callers, Caller body) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                int caller = i;
                pool.execute(() -> {
                    try {
                        start.await();
                        body.run(caller);
                    }
                    catch (Throwable ex) {
                        failures.add(ex);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(90, TimeUnit.SECONDS)).as("every caller finished").isTrue();
        }
        finally {
            pool.shutdownNow();
        }
        return failures;
    }

    /** Holds a lock set on its own thread until closed. */
    private static final class Holder implements AutoCloseable {

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private Thread thread;

        static Holder start(LockSetExecutor executor, LockSetRequest request) throws InterruptedException {
            Holder holder = new Holder();
            CountDownLatch holding = new CountDownLatch(1);
            holder.thread = new Thread(() -> {
                try {
                    executor.execute(request, () -> {
                        holding.countDown();
                        holder.release.await();
                        return null;
                    });
                }
                catch (Throwable ex) {
                    holder.failure.set(ex);
                    holding.countDown();
                }
            }, "lock-holder");
            holder.thread.start();
            assertThat(holding.await(10, TimeUnit.SECONDS)).as("holder acquired its locks").isTrue();
            assertThat(holder.failure.get()).isNull();
            return holder;
        }

        @Override
        public void close() throws InterruptedException {
            this.release.countDown();
            this.thread.join(10_000);
            assertThat(this.thread.isAlive()).as("holder released its locks").isFalse();
        }
    }

    /** Records, from the other instance, whether both stock keys are locked at each step. */
    static class Probe {

        final List<String> observations = new CopyOnWriteArrayList<>();

        void observe(String step) {
            this.observations.add(step + " locked=" + bothLocked());
        }
    }

    public static class StockService {

        private final Probe probe;

        StockService(Probe probe) {
            this.probe = probe;
        }

        @LockSet(keys = "#barcodes", namespace = "stock")
        @Transactional
        public void ship(List<String> barcodes) {
            this.probe.observe("work");
        }
    }

    /** Transaction manager without a database. It only reports when a transaction begins and commits. */
    static class ProbingTransactionManager extends AbstractPlatformTransactionManager {

        private final Probe probe;

        ProbingTransactionManager(Probe probe) {
            this.probe = probe;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            this.probe.observe("begin");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            this.probe.observe("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            this.probe.observe("rollback");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionalConfig {

        @Bean(destroyMethod = "shutdown")
        RedissonClient redissonClient() {
            return Redisson.create(redisConfig());
        }

        @Bean
        Probe probe() {
            return new Probe();
        }

        @Bean
        ProbingTransactionManager transactionManager(Probe probe) {
            return new ProbingTransactionManager(probe);
        }

        @Bean
        StockService stockService(Probe probe) {
            return new StockService(probe);
        }
    }
}
