# After Commit Invalidate

MySQL 을 원본으로, Redis 를 조회 캐시로 쓴다. 쓰기 코드가 바뀐 엔티티를 이벤트로 발행하면,
Spring 의 `@TransactionalEventListener` 가 **DB 커밋이 확정된 뒤에만** 관련 캐시 키를 지운다.
이 모듈은 이 선언 하나로 커밋 후 무효화를 구현하고, 그 선언이 **어디서 조용히 작동하지 않는지** 를 테스트로 고정한다.
같은 저장소의 [write-invalidate](../write-invalidate/README.md) 는 지우는 시점이 다른 방식들을 비교한다.

```java
// 쓰기: 바뀐 엔티티를 그대로 발행
user.changeEmail(email);
eventPublisher.publishEvent(user);

// 소비: CacheEvictable 이면 엔티티가 밝힌 키를 커밋 이후에 지운다
@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
public void evict(CacheEvictable entity) {
	entity.cacheKeys().forEach(this::evictOne);
}
```

쓰기 메서드는 변경한 엔티티를 `publishEvent` 로 발행한다. Spring 은 엔티티를 `PayloadApplicationEvent` 에 담고,
이 리스너는 `CacheEvictable` 을 구현한 엔티티의 이벤트만 받는다. 엔티티가 `cacheKeys()` 로 지울 키를 돌려주므로 같은 리스너를 여러 엔티티에 쓴다.
하이버네이트 엔티티 이벤트는 받지 않는다. 쓰기 메서드가 직접 발행한 이벤트로 `@TransactionalEventListener` 가 커밋·롤백에 어떻게 반응하는지 보려는 것이다.

## Environment

- Java 21
- Spring Boot 3.5.0
- Spring Framework 6.2.7
- Hibernate 6.6.15.Final
- MySQL 8.4.4
- Redis 7
- Testcontainers 1.21.3

## 동작

```mermaid
sequenceDiagram
    participant W as UserCommandService
    participant D as MySQL
    participant R as 다른 요청
    participant C as Redis

    W->>D: UPDATE (미커밋)
    W-->>W: publishEvent(user)
    R->>C: GET → MISS
    R->>D: SELECT (옛 값)
    R->>C: SET 옛 값
    W->>D: COMMIT
    Note over W,C: afterCompletion(STATUS_COMMITTED)
    W->>C: DEL
```

그림에서는 다른 요청이 커밋 전에 DB 에서 옛 값을 읽고 Redis 에 저장하기까지 마친다. 쓰기 요청이 커밋 후 같은 키를 지우므로, 그사이 캐시에 들어간 옛 값도 지워진다.

## 운영 가이드

### 언제 쓰나

쓰기 경로를 모두 파악할 수 있고, 캐시 삭제가 빠졌을 때 TTL 동안 옛 값이 보여도 되는 서비스라면 가장 단순한 커밋 후 무효화다.
커밋 직후 조회부터 최신 값이 필요하다면, 삭제가 끝나기 전에도 그 요구를 맞추는 조회 전략이 따로 필요하다(커밋 후 삭제 방식은 모두 삭제 전까지 옛 값을 보일 수 있다).
프로세스가 죽은 뒤에도 삭제를 재시도해야 한다면 [outbox-invalidate](../outbox-invalidate/README.md) 를 본다.
쓰기 메서드마다 발행을 손으로 넣으므로, 쓰기 경로가 많으면 엔티티 이벤트로 받는 [write-invalidate](../write-invalidate/README.md) 쪽이 빠뜨릴 자리가 적다.

### TTL 정하기

삭제가 빠지거나 실패했을 때 옛 값(또는 "없음")이 얼마나 보일지를 TTL 이 정한다. TTL 은 캐시 항목이 **저장된 시점부터** 만료까지의 시간이다.
커밋 전에 읽은 옛 값이 커밋 뒤에 캐시에 들어가면, 커밋부터 만료까지는 그 적재 지연만큼 TTL 보다 길어진다.
캐시별로 그 노출을 얼마나 허용할지 먼저 정하고, 그 범위에서 TTL 을 조정하며 캐시 적중률과 만료 뒤 재조회로 늘어나는 DB 부하를 확인한다.
이 모듈의 기본값 10분은 운영 권장값이 아니다.

### 새 쓰기 경로를 배포할 때

API·스케줄러·배치에 쓰기 경로를 추가하면 실제 진입점으로 검증한다.
검증 도중 만료되지 않게 Redis 에 옛 값을 채우고 대상 키가 있는지 확인한다. 실제 진입점을 **운영과 같은 트랜잭션 경계**로 호출한다.
운영 호출자가 트랜잭션을 열지 않는 경로라면 테스트도 바깥 트랜잭션을 열지 않는다(열면 운영에서는 버려지는 이벤트가 테스트에서는 그 트랜잭션에 붙어 통과한다).
쓰기 트랜잭션이 커밋된 뒤 조회 API 를 다시 부르기 **전에** Redis 에서 그 키가 사라졌는지 본다. 발행을 빠뜨린 경우와 트랜잭션 밖에서 발행한 경우를 이 한 번의 확인으로 함께 잡는다.

### 삭제 실패를 알아차리기

커밋 후 삭제에서 예외가 나면 Spring 은 ERROR 로그만 남긴다. DB 변경은 이미 커밋됐으므로 쓰기 요청의 성공률로는 알 수 없다.
이 모듈에는 삭제 지표가 없다. 운영에서는 삭제 시도 수와 실패 수를 기록하고 실패율에 알림을 건다([write-invalidate](../write-invalidate/README.md) 의 `cache.evict.failures` 처럼).
장애 뒤 개별 키를 다시 지워야 할 수 있으므로 복구 대상 목록을 남긴다. 이 모듈의 리스너는 키를 차례로 지우다 한 키에서 예외가 나면 나머지 키를 시도하지 않는다.
운영에서는 키별 실패를 처리하고 다음 키를 계속 지우거나, 그대로 둔다면 실패한 키와 **아직 시도하지 않은 키**의 캐시 이름·대상 키를 모두 로그에 남긴다.
Redis 가 복구되면 복구 대상 키를 확인한다. 커밋 뒤 지난 시간과 남은 TTL 의 합이 허용한 노출 시간을 넘는 키는 다시 지운다. 커밋 시각이나 만료 시각을 알 수 없으면 남은 복구 대상 키를 모두 다시 지운다.

### 배포·종료 때

DB 커밋 뒤 프로세스가 종료되면 아직 처리하지 못한 Redis 삭제가 빠질 수 있다. 그 키에 옛 값이 있으면 만료되거나 다시 지워질 때까지 조회에 쓰인다.
배포 때 진행 중인 요청이 캐시 삭제까지 마칠 시간을 주는지(graceful shutdown) 확인한다.

## 보장하는 것

| 상황 | 결과 |
|-----|-----|
| 쓰기 트랜잭션 안에서 발행하고, 커밋 후 Redis 삭제에 성공 | 수정·삭제와 관련된 캐시 키가 지워진다 |
| 커밋 전 | 무효화 리스너는 캐시를 지우지 않는다. 다른 요청은 캐시를 조회하거나 채울 수 있다 |
| 다른 조회가 옛 값을 캐시 삭제 전에 적재 | 삭제가 성공하면 그 값도 지워진다 |
| 발행한 트랜잭션이 롤백 | 무효화 리스너는 캐시를 지우지 않는다 |

## 보장하지 않는 것

| 항목 | 모듈이 고정한 동작 |
|-----|----------------|
| **발행 시점에 트랜잭션이 없는 경로** | 무효화 리스너가 이벤트를 **처리하지 않는다.** DB 저장이 성공했고 그 키에 옛 값이 있다면, 그 값이 캐시에 남는다 |
| 중복 제거 | 한 트랜잭션에서 두 번 알리면 `DEL` 도 두 번 나간다 |
| **실패의 가시성** | 캐시 저장소가 죽어도 커밋은 성공하고 **호출자는 모른다.** 지표도 없고 ERROR 로그 한 줄만 남는다 |
| 커밋 후 삭제 누락 | DB 커밋 뒤 프로세스가 종료되면 아직 처리하지 못한 Redis 삭제가 빠질 수 있다. 테스트하지 않았다. 재시작 뒤에도 삭제를 재시도해야 한다면 [outbox-invalidate](../outbox-invalidate/README.md) 를 쓴다 |
| 삭제 뒤 다시 캐시된 옛 값 | 조회가 쓰기 커밋 전의 SELECT 결과나 커밋 전에 만들어진 읽기 스냅샷(MySQL REPEATABLE READ)에서 옛 값을 얻고, 쓰기 쪽이 키를 지운 **뒤에** 그 값을 캐시에 넣으면 옛 값이 다시 보인다. 캐시에 먼저 넣고 나중에 지워지면 함께 지워진다. 다시 들어간 값은 재적재 시점부터 TTL 동안 남는다. [write-invalidate 의 경합 테스트](../write-invalidate/README.md#커밋-이후에-지워도-남는-경합) 가 재현한다 |

### 발행 시점에 트랜잭션이 없는 경로가 가장 위험하다

`@TransactionalEventListener` 는 `fallbackExecution` 이 기본값 `false` 다.
**발행하는 순간** 열린 트랜잭션이 없으면 이벤트는 처리되지 않고 디버그 로그 한 줄만 남는다.

```java
// TransactionalApplicationListenerMethodAdapter
else {
	// No transactional event execution at all
	if (logger.isDebugEnabled()) {
		logger.debug("No transaction is active - skipping " + event);
	}
}
```

스케줄러·배치처럼 호출자가 트랜잭션을 열어 주지 않는 경로에서 자주 생긴다. 원인은 실행 방식이 아니라 발행 시점의 트랜잭션 부재다.
테스트 소스의 `NonTransactionalUserService` 가 저장에 성공한 뒤 트랜잭션 밖에서 발행하는 경로를 재현한다. `UserCommandService` 와 쓰기·발행 코드가 같지만 무효화되지 않는다.
이 클래스를 제품 코드가 아니라 테스트 소스에 둔 것은 운영 코드에서 그대로 쓰면 무효화 누락이 실제로 일어나기 때문이다.
같은 호출을 `TransactionTemplate` 으로 감싸면 발행 시점에 트랜잭션이 열려 있어 커밋 후 지워진다. 배포 전 확인 방법은 [새 쓰기 경로를 배포할 때](#새-쓰기-경로를-배포할-때) 에 있다.

트랜잭션이 없는데도 DB 가 바뀌는 이유는 Spring Data 의 `save()` 가 자기 트랜잭션을 열고 커밋하기 때문이다
(`SimpleJpaRepository#save` 의 `@Transactional`). 그 트랜잭션은 `save()` 안에서 닫히고,
다음 줄의 `publishEvent` 는 붙을 트랜잭션이 없다. 저장보다 먼저 발행해도 결과는 같다.
따지는 것은 순서가 아니라 **발행하는 순간 트랜잭션이 열려 있느냐**다.

### 실패가 조용하다

리스너의 예외는 Spring 이 잡아 ERROR 로그만 남기고 커밋한 쪽에는 알리지 않는다(아래 절).
이 모듈의 리스너는 `CacheManager` 로 바로 지우고 실패 수를 기록하지 않는다. 그래서 ERROR 로그 말고는 실패 신호가 없다.
[write-invalidate](../write-invalidate/README.md) 의 `CacheEvictListener` 는 같은 실패를 `cache.evict.failures` 로 센다. 운영 대응은 [삭제 실패를 알아차리기](#삭제-실패를-알아차리기) 에 있다.

## 커밋 후 리스너의 예외 처리

`@TransactionalEventListener(phase = AFTER_COMMIT)` 리스너에서 예외가 나면 Spring 은 로그를 남기고 `commit()` 호출자에게 예외를 전하지 않는다.
"`AFTER_COMMIT` 리스너의 예외는 `commit()` 호출자에게 전파되고 이후 순번의 콜백이 실행되지 않는다" 는 설명을 흔히 볼 수 있는데,
이는 **이름이 비슷한 `afterCommit()` 콜백과 혼동한 것**이다.

`@TransactionalEventListener` 가 처음 나온 4.2 부터 이 단계는 `afterCommit()` 이 아니라
`afterCompletion(STATUS_COMMITTED)` 에서 실행된다. spring-tx 4.2.0 · 5.2.0 · 6.2.7 소스에서 모두 같다.

```java
// TransactionalApplicationListenerSynchronization$PlatformSynchronization
@Override
public void afterCompletion(int status) {
	TransactionPhase phase = getTransactionPhase();
	if (phase == TransactionPhase.AFTER_COMMIT && status == STATUS_COMMITTED) {
		processEventWithCallbacks();
	}
	...
}
```

그리고 두 단계의 예외 처리가 다르다.

| 단계 | 예외 처리 | 근거 |
|-----|---------|-----|
| `afterCommit()` | 잡지 않는다 → 호출자에게 전파, 뒤 순번 중단 | `TransactionSynchronizationUtils#invokeAfterCommit` |
| `afterCompletion()` | `Throwable` 을 잡아 로그만 남긴다 | `TransactionSynchronizationUtils#invokeAfterCompletion` |

테스트는 앞 순번 콜백이 예외를 던지는 **시점에 캐시에 옛 값이 남아 있고**, 커밋 호출이 끝난 뒤에는 키가 지워졌는지 확인한다.
마지막 상태만 보면 삭제가 예외보다 먼저 실행된 경우에도 통과하므로, 예외 시점의 상태까지 본다.

## write-invalidate 와의 차이

| | after-commit-invalidate | write-invalidate (`User`) |
|---|---|---|
| 신호 | 엔티티 직접 발행 | 하이버네이트 엔티티 이벤트 + 엔티티 직접 발행 |
| 쓰기 코드의 책임 | 변경을 **알린다** | 하이버네이트 엔티티 이벤트가 생기는 쓰기는 자동 처리, 그 밖의 쓰기(JPQL 벌크·직접 SQL)는 엔티티를 발행 |
| 빠뜨릴 자리 | 쓰기 메서드마다 하나 | 하이버네이트 엔티티 이벤트가 생기지 않는 쓰기 경로 |
| 지울 키를 아는 곳 | 엔티티 (`CacheEvictable`) | 엔티티 (`CacheEvictable`) |
| 중복 제거 | 없다 | 없다 |
| 실패 계수 | 없다 | `cache.evict.failures` (actuator 가 있을 때) |

두 모듈 모두 엔티티가 지울 키를 밝힌다. 차이는 신호를 누가 내느냐다.
이 모듈은 쓰기 경로마다 발행을 손으로 넣으므로 빠뜨릴 수 있다.
write-invalidate 는 하이버네이트 엔티티 이벤트가 생기는 변경을 자동으로 받는다. JPQL 벌크 `UPDATE`·`DELETE` 처럼 개별 엔티티 이벤트가 생기지 않는 경로에는 따로 무효화가 필요하다.

## 개발자가 작성하는 것

| 작성한다 | 작성하지 않는다 |
|---------|-------------|
| `CachePolicy` 상수 | 트랜잭션 훅 등록 |
| 조회 메서드의 `@Cacheable` | 쓰기 메서드의 `@CacheEvict` |
| 엔티티의 `CacheEvictable` | 커밋 시점 판정 |
| 쓰기 메서드의 `publishEvent(entity)` | |

조회가 "없음" 결과도 캐시한다면 신규 등록 때도 발행한다(Redis 캐시는 기본적으로 `null` 을 저장한다).
등록이 커밋되기 전에 다른 요청이 같은 id 를 조회해 `null` 을 캐시에 넣을 수 있고, 등록 후 그 키를 지우지 않으면 만료될 때까지 새 사용자가 조회되지 않는다.
"없음" 을 캐시하지 않는 설정에서는 이 문제가 없다.

## 설정

[ttl-only](../ttl-only/README.md#설정) 와 같은 설정을 복사해 직접 선언한다.

| 클래스 | 역할 |
|-------|-----|
| `config/CachePolicy` | 캐시 이름·값 타입·TTL. 이 모듈에서 TTL 을 생략하면 10분 ([TTL 정하기](#ttl-정하기)) |
| `config/CacheConfig` | 캐시 관리자에 정책을 얹는다(TTL·직렬화·`SCAN`·정책 없는 캐시 차단·`cache-names` 금지). 에러 처리기 등록 |
| `config/ServiceCacheProperties` | `service.cache.clear.scan-batch-size` |
| `cache/CacheEvictor` | `@TransactionalEventListener(AFTER_COMMIT)` 로 `CacheEvictable` 엔티티의 캐시를 지운다 |
| `cache/CacheEvictable`, `cache/CacheKey` | 엔티티가 지울 키를 밝힌다 |

## 실행

```bash
./gradlew :spring-cache:cache-invalidation-strategy:after-commit-invalidate:test
./gradlew :spring-cache:cache-invalidation-strategy:after-commit-invalidate:test -Ptestcontainers
```

경합은 스레드 타이밍이 아니라 바깥 트랜잭션 경계로 재현한다.
`TransactionTemplate` 이 커밋 시점을 쥐고, 끼어드는 조회는 다른 스레드에서 수행해
호출자의 트랜잭션에 참여하지 않게 한다.

## 관련 문서

- [docs/invalidation/after-commit-invalidate.md](../docs/invalidation/after-commit-invalidate.md)
- [docs/invalidation/write-invalidate.md](../docs/invalidation/write-invalidate.md)
- [docs/concepts/dual-write.md](../docs/concepts/dual-write.md)
