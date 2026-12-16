# lockset

[![CI](https://github.com/ChangHwanDev/lockset/actions/workflows/ci.yml/badge.svg)](https://github.com/ChangHwanDev/lockset/actions/workflows/ci.yml)

[English](README.md)

여러 자원을 한 번에 잠그는 Spring Boot 분산락 스타터입니다. 의존성을 추가하고 메서드에 `@LockSet`을 붙이면 됩니다.

```java
@LockSet(keys = "#barcodes", namespace = "stock")
@Transactional
public void ship(List<String> barcodes) {
    // 이 안에서는 barcodes 전부에 대한 락을 쥐고 있다
}
```

> **상태: 초기 버전(0.3.0).** 핵심 동작은 단위 테스트와 실제 Redis 7을 쓰는 통합 테스트로 확인했습니다.

## 왜 만들었나

키 하나를 잠그는 분산락은 예제가 많습니다. 그런데 세트 출고처럼 **한 요청이 여러 재고를 동시에 점유하는 경우**에는 키 하나로 부족합니다.

여러 키를 이어 붙여 락 키 하나로 만드는 방법도 충분하지 않습니다. 완전히 같은 묶음을 잠그는 요청끼리만 서로 막기 때문입니다. `[A, B]`와 `[B, C]`처럼 일부만 겹치는 요청은 락 키가 달라 동시에 실행됩니다.

그래서 구성품마다 락을 따로 잡아야 하는데, 그러면 다음 문제가 생깁니다.

- 두 요청이 같은 구성품을 서로 다른 순서로 잡으면, 상대가 쥔 락을 서로 기다리며 한쪽이 포기할 때까지 둘 다 멈춘다
- 일부만 잡은 채 실패했을 때 이미 잡은 락을 풀어 주지 않으면 다른 요청까지 막힌다
- 락을 잡는 코드와 푸는 코드가 업무 로직에 섞인다

lockset은 이 부분만 맡습니다. 락 자체(대기, 만료 자동 연장, 재진입)는 [Redisson](https://github.com/redisson/redisson)의 `RLock`을 그대로 씁니다.

## 언제 쓰나

분산 락이 DB를 대신하지는 않습니다. 먼저 DB만으로 충분한지 따져 보세요.

**DB만으로 충분한 경우:** DB가 하나이고, 지킬 행이 이미 있고, 트랜잭션이 짧다면 잠금 읽기(`SELECT ... FOR UPDATE`), 조건부 UPDATE(`UPDATE stock SET qty = qty - ? WHERE id = ? AND qty >= ?`), 낙관적 락(`@Version`)을 쓰면 됩니다. 이때 Redis 락은 왕복 한 번만 늘릴 뿐입니다.

**분산 락이 필요한 경우**

- **잠글 행이 없을 때.** 재고를 입출고 이력을 합산해 계산하고, 재고를 선점할 때 행을 INSERT한다고 해 봅시다. 두 요청이 모두 재고가 충분하다고 읽고 둘 다 INSERT할 수 있습니다. `FOR UPDATE`는 읽은 행을 잠글 뿐, 새로 넣을 행은 잠그지 않기 때문입니다(write skew). `READ COMMITTED`에서는 이를 막아 줄 gap lock도 없습니다.
- 자원이 DB 밖에 있을 때: 외부 API, 자체 잠금이 없는 다른 시스템
- 데이터가 DB 여러 개에 걸쳐 있을 때
- 락을 쥔 동안 다른 서비스 호출처럼 느린 작업이 끼어 있어, 그동안 DB 락과 커넥션을 쥐고 있기 부담스러울 때
- 많은 요청이 소수의 같은 행에 몰릴 때. 트랜잭션 전에 락을 잡으면 요청들이 DB 커넥션을 쥔 채가 아니라 Redis에서 기다립니다.

**두 겹으로 쓰세요.** 락은 1차 방어선으로, 평소에 동시 요청을 떼어 놓습니다. 락이 막지 못하는 경우([한계](#한계) 참고)에 대비해 마지막 방어선은 DB에 두세요. 유니크 제약이나 멱등 키가 그 예입니다.

다음 두 설정은 위험을 없애는 것이 아니라 다른 곳으로 옮깁니다.

- 자동 연장(기본값)에서는 JVM이 살아 있는 채로 메서드가 멈추면 락이 계속 연장되어, 같은 키를 기다리는 다른 요청이 모두 대기 시간을 넘깁니다. 메서드 안의 느린 호출에는 시간 제한을 두세요.
- `FAIL_OPEN`은 Redis에 닿지 못하면 락 없이 메서드를 실행합니다. DB가 스스로 데이터의 정확성을 지키고 락은 경합을 줄이는 역할만 할 때 쓰세요.

## 동작 규칙

1. **정렬해서 잡는다.** 키의 중복을 제거하고 정렬한 순서로 하나씩 잡습니다. 모든 요청이 같은 순서로 잡으므로 서로 엇갈려 기다리지 않습니다.
2. **전부 아니면 전무.** 하나라도 못 잡으면 이미 잡은 락을 풀고 메서드를 실행하지 않습니다. 대기 시간은 키마다가 아니라 묶음 전체의 예산입니다.
3. **트랜잭션이 끝난 뒤에 푼다.**
   - 같은 메서드에 `@Transactional`이 있으면 락을 잡은 뒤 트랜잭션이 시작되고, 커밋된 뒤 락이 풀립니다.
   - 이미 시작된 트랜잭션 안에서 호출하면 기본으로 거부합니다. 락을 잡기에는 이미 늦었기 때문입니다([한계](#한계) 참고). 허용해 두었으면 그 트랜잭션이 커밋되거나 롤백될 때까지 락을 보유합니다.
   - 다음 두 경우는 트랜잭션 안으로 보지 않습니다. 메서드 자신의 `@Transactional`이 새 트랜잭션을 시작하거나(`REQUIRES_NEW`) 트랜잭션 없이 실행하면(`NOT_SUPPORTED`), 무엇을 읽기 전에 호출한 쪽의 트랜잭션을 멈추므로 거부하지 않고, 락은 메서드가 끝날 때 풉니다. 커밋이나 롤백 뒤에 도는 `@TransactionalEventListener`는 그 트랜잭션이 이미 끝난 뒤입니다.
4. **Redis에 닿지 못하면 실행하지 않는다.** 기본 정책은 `FAIL_CLOSED`입니다. 락 없이 진행해도 되는 작업만 `FAIL_OPEN`으로 바꿉니다.

## 사용법

Maven Central에 올라가 있습니다.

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

`RedissonClient` 빈이 필요합니다. `redisson-spring-boot-starter`를 쓰거나 직접 등록합니다.

키는 SpEL로 지정합니다. 식 하나가 Collection이나 배열로 평가되면 원소마다 락을 잡습니다. Collection이 아닌 `Iterable`(예: `java.nio.file.Path`, 리스트 위의 지연 뷰)은 키 하나인지 여러 개인지 알 수 없어서 `IllegalArgumentException`으로 거부합니다. 키가 여러 개면 Collection이나 배열로, 하나면 문자열로 넘깁니다. 빈 Collection이나 배열은 키를 더하지 않습니다. 그래서 키가 하나도 남지 않으면 잠글 것이 없으므로 락 없이 메서드를 실행합니다.

키는 값의 `toString()`입니다. 그래서 객체 대신 id를 넘겨야 합니다. `toString()`을 재정의하지 않아 `Object.toString()`을 그대로 쓰는 값(예: `toString()`이 없는 엔티티)은 `IllegalArgumentException`으로 거부합니다. `Order@1b6d3586` 같은 키는 인스턴스마다 달라서 같은 주문끼리도 서로 막지 못하기 때문입니다.

```java
@LockSet(keys = {"#order.id", "#order.barcodes"}, namespace = "stock", waitMillis = 1500)
public void allocate(Order order) { ... }
```

SpEL에서 `#파라미터이름`을 쓰려면 `-parameters` 옵션으로 컴파일해야 합니다. Spring Boot의 Maven, Gradle 플러그인은 기본으로 켜 둡니다.

### 코드 블록만 잠그기

메서드의 일부에만 락이 필요하면 `LockSetTemplate`을 주입받아 씁니다. 키는 어노테이션과 같은 규칙으로 만들어지므로 `on("stock", barcodes)`는 `@LockSet(keys = "#barcodes", namespace = "stock")`과 같은 키를 잠급니다.

```java
public Receipt ship(List<String> barcodes) {
    Order order = validate(barcodes);                                   // 락 없음
    lockSets.on("stock", barcodes).run(() -> stock.deduct(barcodes));   // 락 안
    return notifyShipped(order);                                        // 락 없음
}
```

namespace 뒤의 인자는 각각 키 하나이거나, 키를 담은 Collection이나 배열입니다. namespace 없이 잠그려면 `onKeys(...)`를 쓰고, 블록의 결과를 돌려받으려면 `call(...)`을 씁니다. 대기 시간, 임대 시간, 장애 정책은 설정값을 따르고 호출마다 바꿀 수 있습니다.

```java
int left = lockSets.on("stock", barcodes)
        .waitTime(Duration.ofMillis(1500))
        .onRedisFailure(RedisFailurePolicy.FAIL_OPEN)
        .call(() -> stock.deduct(barcodes));
```

어노테이션과 마찬가지로 트랜잭션은 락 안에서 시작합니다. 예를 들어 `TransactionTemplate`을 씁니다.

```java
lockSets.on("stock", barcodes).run(() ->
        transactionTemplate.executeWithoutResult(status -> stock.deduct(barcodes)));
```

이미 시작된 트랜잭션 안에서 부르면 어노테이션과 마찬가지로 거부합니다. `onExistingTransaction(ExistingTransactionPolicy.ALLOW)`를 주면 블록이 실행되고, 락은 그 트랜잭션이 끝날 때까지 유지되며, 아래 한계가 그대로 적용됩니다.

### 락을 잡지 못했을 때

어노테이션과 `LockSetTemplate` 모두 아래 예외를 던집니다. 두 경우 모두 메서드나 블록은 실행되지 않았고, 잡아 둔 락도 남아 있지 않습니다. 예외는 `LockSetExceptions` 안에 있고 `LockSetException`을 상속합니다.

| 예외 | 언제 | 보통의 대응 |
|---|---|---|
| `LockSetAcquisitionException` | 대기 시간이 끝날 때까지 다른 요청이 키 하나를 쥐고 있었습니다. `getFailedKey()`는 그 키, `getKeys()`는 요청한 키 전체이고 둘 다 접두사와 namespace가 붙어 있습니다. 기다리는 중에 스레드가 인터럽트되어도 이 예외를 던지며, 이때 원인은 `InterruptedException`이고 인터럽트 표시는 다시 세워 둡니다 | `409 Conflict` 또는 나중에 재시도 |
| `LockSetUnavailableException` | Redis에 연결할 수 없고 정책이 `FAIL_CLOSED`입니다 | `503 Service Unavailable` |

나머지 예외는 호출하는 코드의 실수이고, "락이 바쁘다"를 처리하는 핸들러가 삼키지 않도록 일부러 `LockSetException`이 아닙니다. 쓸 수 없는 키나 음수 대기 시간은 `IllegalArgumentException`, 트랜잭션 안에서의 호출은 `IllegalTransactionStateException`입니다([한계](#한계) 참고). 메서드 자신이 던진 예외는 그대로 전달됩니다.

```java
import io.github.changhwandev.lockset.LockSetExceptions.LockSetAcquisitionException;
import io.github.changhwandev.lockset.LockSetExceptions.LockSetUnavailableException;

@RestControllerAdvice
class LockSetErrorHandler {

    @ExceptionHandler(LockSetAcquisitionException.class)
    ProblemDetail busy(LockSetAcquisitionException ex) {
        log.info("Lock busy: {}", ex.getFailedKey());   // 키는 클라이언트에 보여 줄 값이 아닙니다
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "다른 요청이 같은 품목을 처리하고 있습니다");
    }

    @ExceptionHandler(LockSetUnavailableException.class)
    ProblemDetail unavailable(LockSetUnavailableException ex) {
        return ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
```

곧바로 다시 시도하면 대개 또 실패합니다. 같은 키를 기다리느라 대기 시간을 이미 다 썼기 때문입니다. 잠시 뒤에 재시도하거나 호출한 쪽에 맡깁니다.

## 설정

| 속성 | 기본값 | 설명 |
|---|---|---|
| `lockset.enabled` | `true` | `false`이면 락을 잡지 않고 Redis도 필요 없음. `@LockSet` 메서드와 `LockSetTemplate` 블록은 그냥 실행. 키 검사는 그대로 하므로, 락 없이 도는 테스트에서도 거부될 키를 찾아냄 |
| `lockset.key-prefix` | `lockset` | 모든 락 키의 접두사 |
| `lockset.wait` | `3s` | 묶음 전체를 잡는 데 쓸 수 있는 총 대기 시간. `0`이면 기다리지 않음. 음수이면 기동 실패 |
| `lockset.lease` | `0` | 임대 시간. 0 이하이면 보유하는 동안 자동 연장 |
| `lockset.on-redis-failure` | `fail-closed` | Redis에 닿지 못할 때의 동작 |
| `lockset.on-existing-transaction` | `reject` | 이미 시작된 트랜잭션 안에서 락을 요청할 때의 동작. `allow`이면 락을 잡고 그 트랜잭션이 끝날 때까지 보유 |

어노테이션에서는 `waitMillis`, `leaseMillis`, `onRedisFailure`, `onExistingTransaction`으로 메서드별로, `LockSetTemplate`에서는 `waitTime`, `leaseTime`, `onRedisFailure`, `onExistingTransaction`으로 호출별로 바꿀 수 있습니다.

락을 잡고 푸는 과정을 로그로 보려면 디버그 로그를 켭니다.

```properties
logging.level.io.github.changhwandev.lockset=debug
```

## 한계

- `@LockSet`은 `@Transactional`처럼 Spring 프록시로 동작합니다. 같은 클래스 안에서 부르는 호출(`this.ship(...)`)과 private, final 메서드에는 락이 걸리지 않습니다. `LockSetTemplate`은 프록시를 거치지 않으므로 이 제약이 없습니다.
- 락을 잡은 스레드와 푸는 스레드가 같아야 합니다. 리액티브 트랜잭션은 지원하지 않습니다.
- 비동기 메서드는 지원하지 않습니다. `@Async`가 붙었거나 `CompletableFuture`, `Mono`를 돌려주는 메서드는 작업이 끝날 때가 아니라 메서드가 반환될 때 락이 풀립니다.
- 락은 트랜잭션이 시작되기 전에 잡아야 합니다. `@LockSet`은 트랜잭션을 시작하는 메서드에 붙이고, `LockSetTemplate`은 블록 안에서 트랜잭션을 시작합니다. 이미 시작된 트랜잭션 안에서 호출하면 락을 잡지 않고 `IllegalTransactionStateException`을 던집니다. 더 안쪽에서 시작하는 새 트랜잭션(`LockSetTemplate` 블록 안, 또는 락을 건 메서드가 부르는 다른 메서드)은 보이지 않으므로 이때도 `ALLOW`가 필요합니다. 직접 등록한 `TransactionSynchronization`의 `afterCommit` 콜백에서 부르는 경우도 같습니다. 메서드나 호출 하나에만(`onExistingTransaction = ExistingTransactionPolicy.ALLOW`), 또는 전체에(`lockset.on-existing-transaction=allow`) 허용할 수 있습니다. 테스트를 트랜잭션으로 감싸는 테스트(`@Transactional`을 붙인 테스트, `@DataJpaTest`)도 트랜잭션 안이므로, 그런 테스트의 설정에서는 허용해 두거나 `lockset.enabled=false`로 돌립니다. 꺼져 있으면 락을 잡지 않으므로 이 검사도 하지 않습니다. 그래서 그런 테스트로는 운영에서 거부될 호출을 찾지 못합니다. 허용하면 다음 문제가 있습니다.
  - 락을 잡기 전에 읽은 값은 그사이 바뀌었을 수 있고, 스냅샷 격리(MySQL `REPEATABLE READ`)에서는 락을 잡은 뒤에도 락을 잡기 전 시점의 데이터를 읽습니다. 잠금 읽기(`SELECT ... FOR UPDATE`)나 조건부 UPDATE를 함께 써야 합니다.
  - 키 정렬은 호출 한 번 안에서만 됩니다. 두 트랜잭션이 락 묶음을 서로 다른 순서로 여러 번 잡으면 서로 기다리다 한쪽이 시간 초과로 실패할 수 있습니다.
- 임대 시간을 직접 지정했는데 본문이 그보다 오래 걸리면 락이 먼저 만료됩니다. 키가 여러 개면 뒤쪽 키를 기다리는 동안에도 앞쪽 키의 임대 시간이 흐릅니다. 기본값(자동 연장)을 권합니다.
- 락을 쥔 도중에 Redis에 닿지 못하게 되어도 메서드는 결과를 그대로 돌려줍니다. 해제는 실패해 로그에 남고, 호출자는 키 개수와 상관없이 Redisson 시간 초과 한 번만큼 기다립니다. 해제하지 못한 락은 스스로 만료됩니다. 임대 시간을 지정했으면 그 시간 뒤에, 자동 연장이면 Redisson의 `lockWatchdogTimeout`(기본 30초) 뒤에 만료됩니다.
- namespace나 키에 `:`가 들어 있으면 다른 namespace와 키 조합과 충돌할 수 있습니다. 각 부분을 `:`로 이어 붙이기 때문입니다.
- 락을 쥔 채 프로세스가 멈추는 경우(긴 GC 등)까지 막지는 못합니다. 그 수준의 보장이 필요하면 DB 제약이나 fencing 토큰을 함께 써야 합니다.

## 빌드와 테스트

```bash
./gradlew test              # 단위 테스트. Redis가 필요 없다
./gradlew integrationTest   # 실제 Redis(redis://127.0.0.1:6379)에서 실행
```

통합 테스트는 Redisson 클라이언트 두 개를 애플리케이션 인스턴스 두 대로 삼아 다음을 확인합니다.

- 같은 키 묶음에 대해서는 한 번에 한 요청만 실행된다
- `[A, B]`와 `[B, C]`처럼 키 하나만 겹치는 묶음도 서로 막는다
- 같은 키를 반대 순서로 적은 요청끼리 교착에 빠지지 않는다
- 뒤쪽 키를 못 잡으면 이미 잡은 키를 푼다
- 트랜잭션이 커밋될 때까지 락을 쥐고 있다
- `LockSetTemplate`으로 잠근 블록도 다른 인스턴스가 쥔 같은 키를 기다린다
- 본문이 실행되는 동안 락이 자동 연장된다
- Redis에 닿지 못하면 장애 정책대로 동작한다
- 락을 쥔 도중에 Redis가 끊겨도 메서드 결과는 바뀌지 않고, 키가 몇 개든 시간 초과 한 번만큼만 늦어진다

다른 Redis를 쓰려면 `-PredisAddress=redis://host:port -PredisDatabase=15`를 넘기거나 `LOCKSET_REDIS_ADDRESS`, `LOCKSET_REDIS_DATABASE` 환경 변수를 설정합니다. 모든 키는 실행마다 다른 접두사 아래에 만들고, 테스트가 끝나면 남지 않습니다.

Java 17, Spring Boot 4.2, Redisson 4.8 기준입니다. CI에서 단위 테스트는 Java 17, 21, 25로, 통합 테스트는 Redis 7로 돌립니다.

## 라이선스

[MIT](LICENSE)
