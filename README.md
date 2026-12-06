# lockset

[한국어](README.ko.md)

A Spring Boot starter for distributed locks that cover several resources at once. Add the dependency and put `@LockSet` on a method.

```java
@LockSet(keys = "#barcodes", namespace = "stock")
@Transactional
public void ship(List<String> barcodes) {
    // locks on every barcode are held here
}
```

> **Status: early version (0.1.0-SNAPSHOT).** The core behavior is covered by unit tests and by integration tests against a real Redis. The artifact is not published to Maven Central.

## Why

There are many examples of a distributed lock on a single key. A single key is not enough when **one request occupies several stock items at the same time**, as when shipping a bundle. Taking a separate lock for each component leads to these problems:

- When two requests take the same components in different orders, each holds half and waits for the other until both fail.
- When a request fails after taking only some of the locks and does not release them, it blocks other requests too.
- The code that takes and releases locks gets mixed into the business logic.

lockset handles only this part. The lock itself (waiting, automatic expiry renewal, reentrancy) is Redisson's [`RLock`](https://github.com/redisson/redisson), used as is.

## Rules

1. **Acquire in sorted order.** Keys are de-duplicated and acquired one by one in sorted order. Every request acquires in the same order, so no two requests wait on each other.
2. **All or nothing.** If any key cannot be acquired, the locks already taken are released in reverse order and the method is not invoked. The wait time is a budget for the whole set, not per key.
3. **Release after the transaction ends.**
   - If the same method is `@Transactional`, the locks are acquired before the transaction begins and released after it commits.
   - If the method is called inside an existing transaction, the locks are held until that transaction commits or rolls back.
4. **Do not run when Redis cannot be reached.** The default policy is `FAIL_CLOSED`. Switch to `FAIL_OPEN` only for work that may run without the locks.

## Usage

The artifact is not on Maven Central yet, so publish it to your local Maven repository first.

```bash
./gradlew publishToMavenLocal
```

Then add `mavenLocal()` to the repositories of your project and declare the dependency.

```groovy
implementation 'io.github.changhwandev:lockset-spring-boot-starter:0.1.0-SNAPSHOT'
```

A `RedissonClient` bean is required. Use `redisson-spring-boot-starter` or register one yourself.

Keys are given as SpEL. When an expression evaluates to a Collection or an array, a lock is taken for each element.

```java
@LockSet(keys = {"#order.id", "#order.barcodes"}, namespace = "stock", waitMillis = 1500)
public void allocate(Order order) { ... }
```

Using `#parameterName` in SpEL requires compiling with `-parameters`. The Spring Boot Maven and Gradle plugins turn it on by default.

## Configuration

| Property | Default | Description |
|---|---|---|
| `lockset.enabled` | `true` | `@LockSet` is not applied when `false` |
| `lockset.key-prefix` | `lockset` | Prefix of every lock key |
| `lockset.wait` | `3s` | Total time allowed for acquiring the whole set |
| `lockset.lease` | `0` | Lease time. Zero or negative renews automatically while held |
| `lockset.on-redis-failure` | `fail-closed` | Behavior when Redis cannot be reached |

`waitMillis`, `leaseMillis` and `onRedisFailure` can be overridden per method on the annotation.

To see every lock being taken and released, turn on debug logging:

```properties
logging.level.io.github.changhwandev.lockset=debug
```

## How it differs

Based on reading each project's README or article in December 2026.

| Project | Scope |
|---|---|
| [ShedLock](https://github.com/lukas-krecan/ShedLock) | Makes sure a scheduled task runs at most once at the same time. One lock per task name |
| [`@DistributedLock` from the Kurly tech blog](https://helloworld.kurly.com/blog/distributed-redisson-lock/) | Locks a single key and releases after the commit |
| [lock4j](https://github.com/baomidou/lock4j) | Several key expressions are combined into one lock key |
| Redisson `RedissonMultiLock` | An API that groups several locks. The annotation and transaction binding are up to you |
| lockset | Acquires several keys in sorted order, releases after the transaction ends, and lets you choose the failure policy |

Combining several keys into one lock key only excludes requests that lock exactly the same set. Requests whose sets overlap partly, such as `[A, B]` and `[B, C]`, get different lock keys and do not block each other. lockset takes one lock per key, so they do.

## Limitations

- `@LockSet` works through a Spring proxy, like `@Transactional`. A call from inside the same class (`this.ship(...)`) and private or final methods are not locked.
- The thread that acquires the locks must be the one that releases them. Reactive transactions are not supported.
- Asynchronous methods are not supported. With `@Async`, or a method that returns a `CompletableFuture` or `Mono`, the locks are released when the method returns, not when the work finishes.
- Prefer putting `@LockSet` on the method that starts the transaction. When it is called inside a transaction that has already begun:
  - under snapshot isolation (MySQL `REPEATABLE READ`) the transaction may keep reading data from before it got the lock, so use a locking read (`SELECT ... FOR UPDATE`) or a conditional update as well
  - keys are sorted within one call only, so two transactions that call `@LockSet` methods several times in different orders can still wait on each other until one times out
- If you set a lease time and the method runs longer than that, the lock expires first. With several keys, the lease of an earlier key keeps running while a later key is being waited for. The default (automatic renewal) is recommended.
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
- the locks are renewed for as long as the action runs
- an unreachable Redis is handled according to the failure policy

To use another Redis, pass `-PredisAddress=redis://host:port -PredisDatabase=15`, or set `LOCKSET_REDIS_ADDRESS` and `LOCKSET_REDIS_DATABASE`. Every key is created under a prefix unique to the run and is gone by the end of it.

Built against Java 17, Spring Boot 4.2 and Redisson 4.8.

## License

[MIT](LICENSE)
