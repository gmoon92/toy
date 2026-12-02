# Write Invalidate

DB를 바꾼 쪽이 옛 캐시를 지우는 전략이다.
새 값으로 고쳐 넣지 않고 **지우기만** 한다. 다시 만드는 일은 다음에 읽는 쪽이 맡는다.

문제는 "지운다"가 아니라 **"언제 지우는가"** 다.
커밋보다 먼저 지우면, 지운 자리에 다른 요청이 아직 커밋되지 않은 옛 값을 다시 채워 넣는다.
그러면 분명히 지웠는데도 옛 값이 TTL까지 남는다.

이 모듈은 **지우는 시점이 다른 세 가지 방식**을 한자리에 두고 그 차이를 테스트로 드러낸다.
커밋 이후에 지우면 이 문제는 닫히지만, 커밋 전에 읽은 값이 삭제보다 늦게 도착하는 경합은 남는다. 그 한계도 테스트로 고정한다.

## Environment

- Java 21
- Spring Boot 3.5.0
- Hibernate 6.6.15.Final
- MySQL 8.4.4
- Redis 7
- Testcontainers 1.21.3

## 세 가지 방식

| 엔티티 | 무효화 경로 | 쓰기 코드에 캐시가 보이는가 | 커밋 이후 보장 |
|-------|-----------|------------------------|-------------|
| `Article` | `@CacheEvict` | 보인다 | 없음 |
| `User` | 하이버네이트 엔티티 이벤트 + 커밋 이후 일괄 삭제 | 안 보인다 | 있다 |
| `User` | 엔티티 직접 발행(`@TransactionalEventListener(BEFORE_COMMIT)`) + 커밋 이후 일괄 삭제 | 발행 코드만 | 있다 |

같은 엔티티에 두 방식을 함께 걸면 엔티티 이벤트가 `@CacheEvict` 의 실패를 가려버린다.
그래서 엔티티를 나눴고, 이 분리 자체가 리스너의 대상 선별이 동작한다는 증거가 된다.

## 왜 커밋 전에 지워지는가

`@CacheEvict` 와 `@Transactional` 은 둘 다 우선순위 기본값이 `Integer.MAX_VALUE` 다.
동률일 때의 상대 순서는 Spring이 보장하지 않는다.

이 PoC 환경에서 프록시 체인을 열어 보면 캐시가 바깥, 트랜잭션이 안쪽이다.
배치만 보면 안전해 보인다. 그런데 이건 **그 메서드가 트랜잭션을 직접 소유할 때만** 성립한다.

```mermaid
sequenceDiagram
    participant F as 파사드 (@Transactional)
    participant W as ArticleCommandService
    participant R as 다른 요청
    participant C as Redis
    participant D as MySQL

    F->>W: changeTitle()
    W->>D: UPDATE (아직 미커밋)
    W->>C: DEL
    Note over W: 메서드는 끝났지만 트랜잭션은 살아 있다
    R->>C: GET → MISS
    R->>D: SELECT (커밋 전 옛 값)
    R->>C: SET 옛 값
    F->>D: COMMIT
    Note over C: 옛 값이 TTL 까지 고착
```

쓰기 메서드가 바깥 트랜잭션에 참여하는 순간, 어드바이저 배치와 무관하게
evict가 바깥 커밋보다 먼저 끝난다. 파사드가 여러 쓰기를 한 트랜잭션으로 묶으면 바로 성립하는 조건이다.

`RedisCacheManager` 의 `transactionAware()` 를 켜면 이 창은 닫힌다.
다만 `put` 도 함께 지연되기 때문에, 지연된 `put` 이 커밋 직후의 `evict` 보다 늦게 착지할 수 있다.
이 모듈은 완화책을 적용하지 않은 상태를 기준으로 삼는다. 문제를 먼저 보여주는 것이 목적이기 때문이다.

## 커밋 이후에 지우면 어떻게 달라지는가

```mermaid
sequenceDiagram
    participant F as 파사드 (@Transactional)
    participant W as UserCommandService
    participant R as 다른 요청
    participant C as Redis
    participant D as MySQL

    F->>W: changeEmail()
    W->>D: UPDATE (미커밋)
    Note over W: 쓰기 경로에 캐시 코드가 없다
    R->>C: GET → MISS
    R->>D: SELECT (옛 값)
    R->>C: SET 옛 값
    F->>D: COMMIT
    D->>C: 커밋 이후 DEL
    Note over C: 커밋 전에 적재된 값까지 함께 지워진다
```

커밋 전에 끼어든 조회가 옛 값을 다시 심어도, 무효화가 그 뒤에 오므로 함께 걷어낸다.

### 커밋 이후에 지워도 남는 경합

위 그림은 조회가 커밋 **전에** 적재를 끝낸 경우다.
조회가 커밋 전에 옛 값을 읽어 두고, 캐시에 넣는 일은 커밋 후 삭제보다 **늦게** 하면 이야기가 달라진다.

```mermaid
sequenceDiagram
    participant R as 다른 요청
    participant D as MySQL
    participant W as UserCommandService
    participant C as Redis

    R->>C: GET → MISS
    R->>D: SELECT (커밋 전 옛 값)
    W->>D: UPDATE · COMMIT
    W->>C: 커밋 이후 DEL (지울 것이 없다)
    R->>C: SET 옛 값
    Note over C: 옛 값이 TTL 까지 고착
```

삭제는 "그 순간 캐시에 있는 것"만 지운다. 삭제 뒤에 도착하는 옛 값은 막지 못한다.
무효화 시점을 옮기는 것만으로는 닫히지 않는 창이고, TTL 이 마지막 상한이다.
삭제를 한 번 더 늦춰 하는 방법(지연 이중 삭제)은 조회가 얼마나 걸릴지 미리 알 수 없어 확률만 낮춘다
([비표준 기법](../docs/appendix/non-standard-techniques.md)).
창을 구조적으로 닫으려면 옛 값이 새 키에 닿지 못하게 키에 버전을 붙인다([versioned-cache](../docs/invalidation/versioned-cache.md)).
이 모듈은 락 없는 writer 를 쓴다. 락 writer 와 `@Cacheable(sync = true)` 를 함께 쓰면 적재 중에 온 삭제가 적재 뒤로 밀려
락 TTL 안에서는 이 창이 닫힌다. 대신 삭제가 적재를 기다린다([stampede-guard](../stampede-guard/README.md#락-writer-는-적재-중에-온-삭제를-적재-뒤로-미룬다)).

테스트는 조회가 DB 를 읽은 뒤 `put` 직전에 멈추게 해 이 순서를 결정적으로 재현한다.

## 무효화 경로

두 신호원은 같은 리스너, 같은 메서드로 들어온다.

```mermaid
flowchart LR
    H["하이버네이트 POST_INSERT·UPDATE·DELETE<br/>(flush 시점)"] --> J["JpaEntityEventListener<br/>CacheEvictable 만 넘김"]
    P["publishEvent(user)<br/>@TransactionalEventListener(BEFORE_COMMIT)"] --> L
    J --> L["CacheEvictListener.onEntityChanged<br/>엔티티가 밝힌 키"]
    L --> PEND["AfterCommitEvictor<br/>트랜잭션에 커밋 콜백 등록"]
    PEND --> EV[커밋 이후 삭제]
    EV --> C[(Redis DEL)]
```

- 하이버네이트 이벤트는 `JpaEntityEventListener` 가 받는다. 타입 인자(`CacheEvictable`)인 엔티티만 `onEntityChanged` 로 넘긴다.
- 직접 발행은 엔티티를 그대로 `publishEvent` 한다. Spring 이 `PayloadApplicationEvent` 로 감싸 `CacheEvictable` 구현체만 같은 메서드로 넘긴다.
- 신호는 flush 시점이나 커밋 직전에 오지만 지우는 것은 커밋 이후다. 롤백이면 지우지 않는다.
- 같은 키를 여러 번 지목하면 `DEL` 도 그만큼 나간다. 몇 번 지워도 결과가 같으므로 걸러내지 않는다.
  걸러내려면 트랜잭션마다 수집함을 스레드에 묶고 `REQUIRES_NEW` 의 중단·재개까지 직접 다뤄야 해서 코드가 두 배가 된다.

## 설정

이 모듈에 필요한 것만 직접 선언한다. 다른 모듈과 코드가 겹치는 것은 감수한다.

| 클래스 | 역할 |
|-------|-----|
| `config/CachePolicy` | 캐시 이름·값 타입·TTL. TTL 을 생략하면 10분 |
| `config/CacheConfig` | 캐시 관리자에 정책을 얹고(TTL·직렬화·`SCAN`·정책 없는 캐시 차단·`cache-names` 금지), `CacheEvictListener` 빈과 에러 처리기를 등록 |
| `config/JpaConfig` | `CacheEvictListener` 를 하이버네이트 `EventListenerRegistry` 에 붙인다 |
| `config/ServiceCacheProperties` | `service.cache.clear.scan-batch-size` |
| `config/JpaEntityEventListener<T>` | 하이버네이트 이벤트 세 개를 하나로 모으고 타입 인자 `T` 인 엔티티만 넘긴다 |
| `cache/CacheEvictListener` | `CacheEvictable` 엔티티의 키를 커밋 이후에 지운다 |
| `cache/AfterCommitEvictor` | 트랜잭션 안이면 커밋 콜백을 등록해 커밋 이후에, 밖이면 바로 지운다 |
| `cache/CacheEvictMetrics` | 실패 수 `cache.evict.failures` |
| `cache/CacheEvictable`, `cache/CacheKey` | 엔티티가 지울 키를 밝힌다 |

이 모듈의 규칙은 "엔티티가 `CacheEvictable` 이면 그 키를 지운다" 하나뿐이라 규칙 추상화를 두지 않는다.

`Article` 은 `CacheEvictable` 을 구현하지 않으므로 리스너가 건너뛴다. `@CacheEvict` 와 TTL 로만 만료된다.

## 개발자가 작성하는 것

| 작성한다 | 작성하지 않는다 |
|---------|-------------|
| `CachePolicy` 상수 | evict 호출 코드 |
| 조회 메서드의 `@Cacheable` | 쓰기 메서드의 `@CacheEvict` |
| 엔티티의 `CacheEvictable` | 트랜잭션 훅 등록 |
| JPA 를 거치지 않는 쓰기라면 `publishEvent(entity)` | |

`UserCommandService` 에는 캐시라는 단어가 등장하지 않는다.
무효화가 서비스 메서드 선언이 아니라 **엔티티가 바뀌었다는 사실**에서 파생되기 때문이다.
새 쓰기 경로를 추가해도 빠뜨릴 자리가 없다.

## 실행

```bash
./gradlew :spring-cache:cache-invalidation-strategy:write-invalidate:test
./gradlew :spring-cache:cache-invalidation-strategy:write-invalidate:test -Ptestcontainers
```

경합은 스레드 타이밍이 아니라 **바깥 트랜잭션 경계**로 재현한다.
`TransactionTemplate` 이 커밋 시점을 쥐고, 조회는 다른 스레드에서 수행해
호출자의 트랜잭션에 참여하지 않게 한다. 어드바이저 순서에 의존하지 않으므로 결과가 항상 같다.

미보장 동작인 어드바이저 순서 자체는 테스트로 고정하지 않았다.
버전 업그레이드에서 바뀌는 것이 정상이고, 고정하면 거짓 실패가 된다.

## 테스트가 고정한 동작

| 상황 | `@CacheEvict` (Article) | 엔티티 이벤트 (User) |
|-----|------------------------|--------------------|
| 쓰기가 트랜잭션을 직접 소유 | 변경값 반환 | 변경값 반환 |
| 바깥 트랜잭션 참여, 커밋 전 | 캐시가 이미 비워짐 | 캐시 유지 |
| 커밋 전 조회가 끼어듦 | **옛 값 고착** | 커밋 후 무효화가 걷어냄 |
| 커밋 전에 읽은 옛 값을 커밋 후 삭제보다 늦게 적재 | 검증 안 함 | **옛 값 고착** (무효화 시점으로는 못 막음) |
| 무효화 뒤 반복 조회 | 해당 없음 | 첫 조회만 DB 1회 |
| 롤백 | 캐시는 이미 삭제됨 (미스 1회 손실) | 무효화 없음 |
| 지연 로딩 프록시로 변경 | 해당 없음 | 무효화됨 |
| 새 엔티티 저장, 커밋 전 조회가 '없음' 을 적재 | 해당 없음 | 커밋 후 무효화가 걷어냄 |
| 벌크 UPDATE | 해당 없음 | **옛 값 남음** (엔티티 이벤트 없음) |

그 밖에 다음을 고정한다.

- `CacheEvictable` 을 구현하지 않은 엔티티는 같은 커밋에 섞여 있어도 무효화되지 않는다
- 무효화 대상 키를 얻으려고 DB를 다시 읽지 않는다
- Redis가 죽어도 커밋은 성공하고 호출자에게 예외가 새어나가지 않는다
- JPA를 거치지 않은 변경을 애플리케이션 이벤트로 알려도 같은 파이프라인이 캐시를 지운다

Redis 장애 항목이 중요하다.
커밋 이후에 실행되는 코드에서 예외가 새어나가면 DB는 이미 커밋된 상태인데 호출자는 롤백으로 오해한다.
삭제는 Spring 트랜잭션 동기화의 `afterCompletion` 에서 실행되고, `AfterCommitEvictor` 가 키마다 예외를 잡아 실패 수만 센다.

## 관련 문서

- [docs/invalidation/write-invalidate.md](../docs/invalidation/write-invalidate.md)
- [docs/invalidation/entity-event-invalidate.md](../docs/invalidation/entity-event-invalidate.md)
- [docs/concepts/dual-write.md](../docs/concepts/dual-write.md)
