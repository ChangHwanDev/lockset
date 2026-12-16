# lockset

[![CI](https://github.com/ChangHwanDev/lockset/actions/workflows/ci.yml/badge.svg)](https://github.com/ChangHwanDev/lockset/actions/workflows/ci.yml)

[한국어](README.ko.md)

A Spring Boot starter for distributed locks that cover several resources at once. Add the dependency and put `@LockSet` on a method.

```java
@LockSet(keys = "#barcodes", namespace = "stock")
@Transactional
public void ship(List<String> barcodes) {
    // locks on every barcode are held here
}
```

> **Status: early version (0.3.0).** The core behavior is covered by unit tests and by integration tests against a real Redis 7.

## Why

There are many examples of a distributed lock on a single key. A single key is not enough when **one request occupies several stock items at the same time**, as when shipping a bundle.

Joining the keys into one lock key is not enough either. It only excludes requests that lock exactly the same set. Requests whose sets overlap partly, such as `[A, B]` and `[B, C]`, get different lock keys and run at the same time.

So each component needs its own lock, and that leads to these problems:

- When two requests take the same components in different orders, each waits for a lock the other holds, and both are stuck until one of them gives up.
- When a request fails after taking only some of the locks and does not release them, it blocks other requests too.
- The code that takes and releases locks gets mixed into the business logic.

lockset handles only this part. The lock itself (waiting, automatic expiry renewal, reentrancy) is Redisson's [`RLock`](https://github.com/redisson/redisson), used as is.

## When to use it

A distributed lock does not replace the database. Check first whether the database alone is enough.

**The database is enough** when there is one database, the rows to protect already exist, and the transaction is short. Use a locking read (`SELECT ... FOR UPDATE`), a conditional update (`UPDATE stock SET qty = qty - ? WHERE id = ? AND qty >= ?`) or optimistic locking (`@Version`). A Redis lock adds nothing there but a round trip.

**A distributed lock helps** when:

- **there is no row to lock.** Say stock is computed by summing a ledger of movements, and reserving stock inserts a row. Two requests can both read enough stock and both insert, because `FOR UPDATE` locks the rows that were read, not the row about to be inserted (write skew). Under `READ COMMITTED` there are no gap locks to stop it either.
- the resource is outside the database, such as an external API or another system with no locking of its own
- the data spans more than one database
- the work under the lock includes slow steps, such as a call to another service, and holding a database lock and connection for that long would hurt
- many requests contend for the same few rows. Taken before the transaction, the lock makes them wait in Redis rather than while holding a database connection.

**Use it in two layers.** The lock is the first line: it keeps concurrent requests apart in the normal case. Keep a last line in the database, such as a unique constraint or an idempotency key, for the cases a lock cannot cover (see [Limitations](#limitations)).

Two settings move the risk elsewhere:

- With automatic renewal (the default), a method that hangs while the JVM stays alive keeps its locks renewed, and every other request for those keys times out. Put timeouts on the slow calls inside it.
- `FAIL_OPEN` runs the method without locks when Redis cannot be reached. Use it only when the database keeps the data correct on its own and the lock only reduces contention.

## Rules

1. **Acquire in sorted order.** Keys are de-duplicated and acquired one by one in sorted order. Every request acquires in the same order, so no two requests wait on each other.
2. **All or nothing.** If any key cannot be acquired, the locks already taken are released and the method is not invoked. The wait time is a budget for the whole set, not per key.
3. **Release after the transaction ends.**
   - If the same method is `@Transactional`, the locks are acquired before the transaction begins and released after it commits.
   - A call inside a transaction that has already begun is rejected by default, because the locks would come too late (see [Limitations](#limitations)). When it is allowed, the locks are held until that transaction commits or rolls back.
   - Two calls are not taken as inside a transaction. A method whose own `@Transactional` begins a new transaction (`REQUIRES_NEW`) or runs without one (`NOT_SUPPORTED`) suspends the caller's transaction before it reads anything, and its locks are released when it returns. A `@TransactionalEventListener` that runs after the commit or rollback runs after that transaction has ended.
4. **Do not run when Redis cannot be reached.** The default policy is `FAIL_CLOSED`. Switch to `FAIL_OPEN` only for work that may run without the locks.

## Usage

The artifact is on Maven Central.

Gradle:

```groovy
implementation 'io.github.changhwandev:lockset-spring-boot-starter:0.3.0'
```

Maven:

```xml
<dependency>
    <groupId>io.github.changhwandev</groupId>
    <artifactId>lockset-spring-boot-starter</artifactId>
    <version>0.3.0</version>
</dependency>
```

A `RedissonClient` bean is required. Use `redisson-spring-boot-starter` or register one yourself.

Keys are given as SpEL. When an expression evaluates to a Collection or an array, a lock is taken for each element. Any other `Iterable`, such as a `java.nio.file.Path` or a lazy view over a list, is rejected with `IllegalArgumentException`, because it does not say whether it is one key or several. Pass a Collection or an array for several keys, or a String for one. An empty Collection or array adds no key, and when that leaves no key at all, there is nothing to lock and the method runs without locks.

A key is the `toString()` of the value, so pass the id rather than the object. A value whose class keeps `Object.toString()`, such as an entity without one, is rejected with `IllegalArgumentException`, because `Order@1b6d3586` would differ for each instance and the same order would not be locked against itself.

```java
@LockSet(keys = {"#order.id", "#order.barcodes"}, namespace = "stock", waitMillis = 1500)
public void allocate(Order order) { ... }
```

Using `#parameterName` in SpEL requires compiling with `-parameters`. The Spring Boot Maven and Gradle plugins turn it on by default.

### Locking a block of code

When only part of a method needs the locks, inject `LockSetTemplate`. Keys follow the same rules as the annotation, so `on("stock", barcodes)` locks the same keys as `@LockSet(keys = "#barcodes", namespace = "stock")`.

```java
public Receipt ship(List<String> barcodes) {
    Order order = validate(barcodes);                                   // no locks
    lockSets.on("stock", barcodes).run(() -> stock.deduct(barcodes));   // locked
    return notifyShipped(order);                                        // no locks
}
```

Each argument after the namespace is one key, or a Collection or array of keys. Use `onKeys(...)` for keys without a namespace, and `call(...)` to return the result of the block. The wait time, lease time and failure policy come from the properties and can be set per call:

```java
int left = lockSets.on("stock", barcodes)
        .waitTime(Duration.ofMillis(1500))
        .onRedisFailure(RedisFailurePolicy.FAIL_OPEN)
        .call(() -> stock.deduct(barcodes));
```

As with the annotation, start the transaction inside the locks, for example with `TransactionTemplate`:

```java
lockSets.on("stock", barcodes).run(() ->
        transactionTemplate.executeWithoutResult(status -> stock.deduct(barcodes)));
```

A call inside a transaction that has already begun is rejected, as with the annotation. With `onExistingTransaction(ExistingTransactionPolicy.ALLOW)` the block runs and keeps its locks until that transaction completes, and the limitations below apply.

### When the locks cannot be taken

Both the annotation and `LockSetTemplate` throw these, and in both cases the method or block has not run and no lock is left held. The exceptions are nested in `LockSetExceptions` and extend `LockSetException`.

| Exception | When | Usual response |
|---|---|---|
| `LockSetAcquisitionException` | A key was still held by another request when the wait time ran out. `getFailedKey()` is that key and `getKeys()` the whole set, both with the prefix and namespace. Also thrown when the thread is interrupted while waiting; the cause is then an `InterruptedException` and the interrupt flag is set again | `409 Conflict`, or retry later |
| `LockSetUnavailableException` | Redis could not be reached and the policy is `FAIL_CLOSED` | `503 Service Unavailable` |

The other exceptions are mistakes in the calling code and are deliberately not `LockSetException`s, so that a handler for busy locks does not hide them: `IllegalArgumentException` for a key or wait time that cannot be used, and `IllegalTransactionStateException` for a call inside a transaction (see [Limitations](#limitations)). An exception thrown by the method itself passes through unchanged.

```java
import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;

@RestControllerAdvice
class LockSetErrorHandler {

    @ExceptionHandler(LockSetAcquisitionException.class)
    ProblemDetail busy(LockSetAcquisitionException ex) {
        log.info("Lock busy: {}", ex.getFailedKey());   // the key is not meant for the client
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The items are being changed by another request");
    }

    @ExceptionHandler(LockSetUnavailableException.class)
    ProblemDetail unavailable(LockSetUnavailableException ex) {
        return ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
```

A retry right away usually fails again, because the wait time was already spent waiting for the same key. Retry after a delay, or let the caller decide.

## Configuration

| Property | Default | Description |
|---|---|---|
| `lockset.enabled` | `true` | When `false`, no lock is taken and Redis is not needed: `@LockSet` methods and `LockSetTemplate` blocks only run. Keys are still checked, so a test that runs without locks finds a key that would be rejected with them |
| `lockset.key-prefix` | `lockset` | Prefix of every lock key |
| `lockset.wait` | `3s` | Total time allowed for acquiring the whole set. `0` does not wait. A negative value fails at startup |
| `lockset.lease` | `0` | Lease time. Zero or negative renews automatically while held |
| `lockset.on-redis-failure` | `fail-closed` | Behavior when Redis cannot be reached |
| `lockset.on-existing-transaction` | `reject` | Behavior when locks are requested inside a transaction that has already begun. `allow` takes them and holds them until it completes |

`waitMillis`, `leaseMillis`, `onRedisFailure` and `onExistingTransaction` can be overridden per method on the annotation, and `waitTime`, `leaseTime`, `onRedisFailure` and `onExistingTransaction` per call on `LockSetTemplate`.

To see every lock being taken and released, turn on debug logging:

```properties
logging.level.io.github.changhwandev.lockset=debug
```

## Limitations

- `@LockSet` works through a Spring proxy, like `@Transactional`. A call from inside the same class (`this.ship(...)`) and private or final methods are not locked. `LockSetTemplate` does not go through a proxy and has no such restriction.
- The thread that acquires the locks must be the one that releases them. Reactive transactions are not supported.
- Asynchronous methods are not supported. With `@Async`, or a method that returns a `CompletableFuture` or `Mono`, the locks are released when the method returns, not when the work finishes.
- Take the locks before the transaction begins: put `@LockSet` on the method that starts the transaction, or start the transaction inside a `LockSetTemplate` block. A call inside a transaction that has already begun takes no lock and throws `IllegalTransactionStateException`. A new transaction begun further in, inside a `LockSetTemplate` block or in another method that the locked method calls, cannot be seen and needs `ALLOW` as well, and so does a call from the `afterCommit` callback of a `TransactionSynchronization` registered by hand. It can be allowed for one method or call (`onExistingTransaction = ExistingTransactionPolicy.ALLOW`) or for all of them (`lockset.on-existing-transaction=allow`). A test that runs in a test-managed transaction (`@Transactional` on the test, `@DataJpaTest`) is inside a transaction as well, so allow it in the configuration of those tests, or run them with `lockset.enabled=false`, where no lock is taken and this check does not apply, so those tests do not show a call that production rejects. When it is allowed:
  - what the transaction read before the locks may have changed since, and under snapshot isolation (MySQL `REPEATABLE READ`) it keeps reading data from before it got the locks, so use a locking read (`SELECT ... FOR UPDATE`) or a conditional update as well
  - keys are sorted within one call only, so two transactions that take lock sets several times in different orders can still wait on each other until one times out
- If you set a lease time and the method runs longer than that, the lock expires first. With several keys, the lease of an earlier key keeps running while a later key is being waited for. The default (automatic renewal) is recommended.
- If Redis becomes unreachable while the locks are held, the method still returns its result. The release fails and is logged, and the caller waits for one Redisson timeout, however many keys there are. Locks that could not be released expire on their own: after the lease time, or with automatic renewal after Redisson's `lockWatchdogTimeout` (30 seconds by default).
- A namespace or key that contains `:` can collide with another namespace and key pair, because the parts are joined with `:`.
- It cannot protect against a process that stalls while holding the locks, such as a long GC pause. If you need that guarantee, combine it with a database constraint or a fencing token.

## Build and test

```bash
./gradlew test              # unit tests, no Redis needed
./gradlew integrationTest   # against a real Redis at redis://127.0.0.1:6379
```

The integration tests use two Redisson clients as two application instances and check that:

- only one caller at a time runs for the same keys
- sets that share only one key, such as `[A, B]` and `[B, C]`, exclude each other
- callers naming the same keys in opposite order do not deadlock
- keys already taken are released when a later key is busy
- the locks are held until the transaction has committed
- a block locked with `LockSetTemplate` waits for the same keys held by another instance
- the locks are renewed for as long as the action runs
- an unreachable Redis is handled according to the failure policy
- losing Redis while the locks are held does not change the result of the method, and delays it by one timeout however many keys are held

To use another Redis, pass `-PredisAddress=redis://host:port -PredisDatabase=15`, or set `LOCKSET_REDIS_ADDRESS` and `LOCKSET_REDIS_DATABASE`. Every key is created under a prefix unique to the run and is gone by the end of it.

Built against Java 17, Spring Boot 4.2 and Redisson 4.8. CI runs the unit tests on Java 17, 21 and 25 and the integration tests on Redis 7.

## License

[MIT](LICENSE)
