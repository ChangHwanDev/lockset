# lockset

[English](README.md)

여러 자원을 한 번에 잠그는 Spring Boot 분산락 스타터입니다. 의존성을 추가하고 메서드에 `@LockSet`을 붙이면 됩니다.

```java
@LockSet(keys = "#barcodes", namespace = "stock")
@Transactional
public void ship(List<String> barcodes) {
    // 이 안에서는 barcodes 전부에 대한 락을 쥐고 있다
}
```

> **상태: 초기 버전(0.1.0-SNAPSHOT).** 핵심 동작은 단위 테스트와 실제 Redis를 쓰는 통합 테스트로 확인했습니다. Maven Central에는 아직 올리지 않았습니다.

## 왜 만들었나

키 하나를 잠그는 분산락은 예제가 많습니다. 그런데 세트 출고처럼 **한 요청이 여러 재고를 동시에 점유하는 경우**에는 키 하나로 부족합니다. 구성품마다 락을 따로 잡으면 다음 문제가 생깁니다.

- 두 요청이 같은 구성품들을 서로 다른 순서로 잡으면, 각자 절반씩 쥔 채 상대를 기다리다 둘 다 실패한다
- 일부만 잡은 채 실패했을 때 이미 잡은 락을 풀어 주지 않으면 다른 요청까지 막힌다
- 락을 잡는 코드와 푸는 코드가 업무 로직에 섞인다

lockset은 이 부분만 맡습니다. 락 자체(대기, 만료 자동 연장, 재진입)는 [Redisson](https://github.com/redisson/redisson)의 `RLock`을 그대로 씁니다.

## 동작 규칙

1. **정렬해서 잡는다.** 키의 중복을 제거하고 정렬한 순서로 하나씩 잡습니다. 모든 요청이 같은 순서로 잡으므로 서로 엇갈려 기다리지 않습니다.
2. **전부 아니면 전무.** 하나라도 못 잡으면 이미 잡은 락을 역순으로 풀고 메서드를 실행하지 않습니다. 대기 시간은 키마다가 아니라 묶음 전체의 예산입니다.
3. **트랜잭션이 끝난 뒤에 푼다.**
   - 같은 메서드에 `@Transactional`이 있으면 락을 잡은 뒤 트랜잭션이 시작되고, 커밋된 뒤 락이 풀립니다.
   - 이미 트랜잭션 안에서 호출되면 그 트랜잭션이 커밋되거나 롤백될 때까지 락을 보유합니다.
4. **Redis에 닿지 못하면 실행하지 않는다.** 기본 정책은 `FAIL_CLOSED`입니다. 락 없이 진행해도 되는 작업만 `FAIL_OPEN`으로 바꿉니다.

## 사용법

아직 Maven Central에 없으므로 먼저 로컬 Maven 저장소에 올립니다.

```bash
./gradlew publishToMavenLocal
```

그다음 쓰려는 프로젝트의 repositories에 `mavenLocal()`을 추가하고 의존성을 선언합니다.

```groovy
implementation 'io.github.changhwandev:lockset-spring-boot-starter:0.1.0-SNAPSHOT'
```

`RedissonClient` 빈이 필요합니다. `redisson-spring-boot-starter`를 쓰거나 직접 등록합니다.

키는 SpEL로 지정합니다. 식 하나가 Collection이나 배열로 평가되면 원소마다 락을 잡습니다.

```java
@LockSet(keys = {"#order.id", "#order.barcodes"}, namespace = "stock", waitMillis = 1500)
public void allocate(Order order) { ... }
```

SpEL에서 `#파라미터이름`을 쓰려면 `-parameters` 옵션으로 컴파일해야 합니다. Spring Boot의 Maven, Gradle 플러그인은 기본으로 켜 둡니다.

## 설정

| 속성 | 기본값 | 설명 |
|---|---|---|
| `lockset.enabled` | `true` | `false`이면 `@LockSet`을 적용하지 않음 |
| `lockset.key-prefix` | `lockset` | 모든 락 키의 접두사 |
| `lockset.wait` | `3s` | 묶음 전체를 잡는 데 쓸 수 있는 총 대기 시간 |
| `lockset.lease` | `0` | 임대 시간. 0 이하이면 보유하는 동안 자동 연장 |
| `lockset.on-redis-failure` | `fail-closed` | Redis에 닿지 못할 때의 동작 |

`waitMillis`, `leaseMillis`, `onRedisFailure`는 어노테이션에서 메서드별로 바꿀 수 있습니다.

락을 잡고 푸는 과정을 로그로 보려면 디버그 로그를 켭니다.

```properties
logging.level.io.github.changhwandev.lockset=debug
```

## 다른 것과의 차이

2026년 12월에 각 프로젝트의 README와 글을 읽고 정리했습니다.

| 대상 | 범위 |
|---|---|
| [ShedLock](https://github.com/lukas-krecan/ShedLock) | 스케줄 작업이 동시에 한 번만 실행되게 한다. 작업 이름당 락 하나 |
| [컬리 기술 블로그의 `@DistributedLock`](https://helloworld.kurly.com/blog/distributed-redisson-lock/) | 키 하나를 잠그고 커밋 뒤에 푼다 |
| [lock4j](https://github.com/baomidou/lock4j) | 키 식을 여러 개 적으면 락 키 하나로 합쳐진다 |
| Redisson `RedissonMultiLock` | 여러 락을 묶는 API. 어노테이션과 트랜잭션 결합은 직접 붙여야 한다 |
| lockset | 여러 키를 정렬해 잡고, 트랜잭션이 끝난 뒤 풀고, 장애 시 정책을 고른다 |

여러 키를 락 키 하나로 합치는 방식은 완전히 같은 묶음을 잠그는 요청끼리만 서로 막습니다. `[A, B]`와 `[B, C]`처럼 일부만 겹치는 요청은 락 키가 달라 서로 막지 못합니다. lockset은 키마다 락을 따로 잡으므로 이 경우도 막습니다.

## 한계

- `@LockSet`은 `@Transactional`처럼 Spring 프록시로 동작합니다. 같은 클래스 안에서 부르는 호출(`this.ship(...)`)과 private, final 메서드에는 락이 걸리지 않습니다.
- 락을 잡은 스레드와 푸는 스레드가 같아야 합니다. 리액티브 트랜잭션은 지원하지 않습니다.
- 비동기 메서드는 지원하지 않습니다. `@Async`가 붙었거나 `CompletableFuture`, `Mono`를 돌려주는 메서드는 작업이 끝날 때가 아니라 메서드가 반환될 때 락이 풀립니다.
- `@LockSet`은 트랜잭션을 시작하는 메서드에 붙이는 것을 권합니다. 이미 시작된 트랜잭션 안에서 호출하면 다음 문제가 있습니다.
  - 스냅샷 격리(MySQL `REPEATABLE READ`)에서는 락을 잡은 뒤에도 락을 잡기 전 시점의 데이터를 읽을 수 있습니다. 잠금 읽기(`SELECT ... FOR UPDATE`)나 조건부 UPDATE를 함께 써야 합니다.
  - 키 정렬은 호출 한 번 안에서만 됩니다. 두 트랜잭션이 `@LockSet` 메서드를 서로 다른 순서로 여러 번 부르면 서로 기다리다 한쪽이 시간 초과로 실패할 수 있습니다.
- 임대 시간을 직접 지정했는데 본문이 그보다 오래 걸리면 락이 먼저 만료됩니다. 키가 여러 개면 뒤쪽 키를 기다리는 동안에도 앞쪽 키의 임대 시간이 흐릅니다. 기본값(자동 연장)을 권합니다.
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
- 본문이 실행되는 동안 락이 자동 연장된다
- Redis에 닿지 못하면 장애 정책대로 동작한다

다른 Redis를 쓰려면 `-PredisAddress=redis://host:port -PredisDatabase=15`를 넘기거나 `LOCKSET_REDIS_ADDRESS`, `LOCKSET_REDIS_DATABASE` 환경 변수를 설정합니다. 모든 키는 실행마다 다른 접두사 아래에 만들고, 테스트가 끝나면 남지 않습니다.

Java 17, Spring Boot 4.2, Redisson 4.8 기준입니다.

## 라이선스

[MIT](LICENSE)
