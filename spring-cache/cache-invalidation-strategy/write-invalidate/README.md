# Write Invalidate

DB를 바꾼 쪽이 옛 캐시를 지우는 전략이다.
새 값으로 고쳐 넣지 않고 **지우기만** 한다. 다음 조회에서 캐시 미스가 나면 DB 를 읽어 캐시를 다시 채운다.
쓰기 경로가 캐시 값을 만들 필요가 없어 단순하다. 대가는 지운 키를 다시 채우는 DB 조회이고, 적재 전에 조회가 몰리면 DB 를 여러 번 읽는다([stampede-guard](../stampede-guard/README.md)).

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

## 운영 가이드

### 언제 쓰나

자주 읽고 드물게 바뀌는 데이터에서, 변경 직후 다시 채우는 DB 조회와 짧은 동안의 옛 값 노출을 감당할 수 있다면 기본 선택지다.
쓰기가 잦아 같은 키가 계속 비워지면 캐시 적중률이 떨어지므로 캐시 대상인지부터 다시 본다.
커밋 직후 모든 조회에 새 값이 보여야 한다면 이 전략만으로는 부족하다(아래 "커밋 이후에 지워도 남는 경합").
삭제는 반드시 **커밋 이후**에 한다. 이 모듈의 `User` 경로(엔티티 이벤트 + 커밋 후 삭제)가 그 형태다.

### TTL 정하기

삭제가 실패하거나 늦게 도착한 옛 값이 남았을 때 그 값이 얼마나 오래 보일지를 TTL 이 정한다. TTL 은 캐시 항목이 **적재된 시점부터**의 만료 시간이다.
커밋 뒤에 적재된 옛 값은 적재 시점부터 TTL 이 지나면 만료되고, 이전 스냅샷에서 다시 적재되면 그때부터 다시 센다.
허용 노출 시간을 커밋 기준으로 정했다면 커밋부터 마지막 옛 값 적재까지의 최대 지연에 TTL 을 더해 판단한다. 그 지연에 상한을 둘 수 없다면 TTL 만으로는 커밋 기준의 노출 상한을 보장하지 못한다.
캐시별로 옛 값을 얼마나 오래 보여 줘도 되는지 먼저 정하고, 후보 TTL 로 캐시 적중률·DB 조회량·조회 지연을 함께 비교한다.
이 PoC 의 기본값 10분은 운영 권장값이 아니다.

### 삭제가 실패했을 때

`AfterCommitEvictor` 는 키별 삭제 예외를 호출자에게 전하지 않고 `cache.evict.failures` 로 센다(actuator 로 `MeterRegistry` 가 있을 때).
그래서 쓰기가 성공해도 옛 캐시 값이 TTL 까지 남을 수 있다. 이 모듈에는 삭제 재시도가 없다.

| 확인 | 내용 |
|-----|-----|
| 지표 | `cache.evict.failures` 의 증가율과 Redis 오류율을 함께 본다 |
| 복구 | 재시도 경로가 없다. Redis 가 복구되면 삭제 실패가 난 시간대의 커밋을 변경 이력이나 쓰기 로그에서 찾고, 캐시 이름과 키 규칙으로 대상 키를 구해 지운다. 대표 키를 다시 조회해 최신 값으로 채워지는지 확인한다. 키를 알 수 없다면 그 캐시의 TTL 과 늦은 적재 가능성을 감안해 만료를 기다린다 |
| 유실까지 막아야 하면 | 삭제 지시를 DB 에 남겨 재시도하는 [outbox-invalidate](../outbox-invalidate/README.md) 를 쓴다 |

### 새 쓰기 경로를 추가할 때

일반 JPA 엔티티 변경은 하이버네이트 이벤트로 삭제가 예약되므로 쓰기 메서드마다 삭제 코드를 넣지 않아도 된다.
벌크 UPDATE·직접 SQL 처럼 엔티티 이벤트가 생기지 않는 경로는 다르다. 지울 키를 먼저 식별한다. 바뀌는 필드가 캐시 키에 들어 있다면 변경 전 키를 UPDATE 전에 확보하고 변경 후 키(이전 조회가 "없음" 을 넣었을 수 있다)도 포함한다.
그리고 **변경을 수행한 트랜잭션 안에서 커밋 전에** 그 키들을 내놓는 `CacheEvictable` 엔티티를 `publishEvent(entity)` 로 발행한다.
리스너는 `BEFORE_COMMIT` 단계에서 받으므로 커밋 뒤에 발행하면 무효화가 빠진다. 실제 쓰기 진입점에서 커밋하면 키가 지워지고 롤백하면 남는지 확인한다.

### 도입하거나 설정을 바꿀 때 확인할 것

실제 쓰기 진입점(파사드 포함)에서 다음을 확인한다. Spring·Redis 버전이나 트랜잭션 구성을 바꿀 때도 다시 본다.

- 커밋 뒤에 삭제된다
- 롤백하면 캐시가 그대로다
- `MeterRegistry` 가 있는 환경에서 커밋 후 Redis 키 삭제가 실패하도록 재현해, DB 변경이 커밋되고 호출이 성공하며 `cache.evict.failures` 가 오르는지(계측이 빠졌는지 실패가 없는지를 구분한다)
- 한 트랜잭션에서 같은 키가 여러 번 등록되는 경로라면 쓰기당 `DEL` 호출 수

## 세 가지 방식

| 엔티티 | 무효화 계기 | 쓰기 코드에 필요한 것 | 삭제 시도 시점 |
|-------|-----------|----------------------|--------------|
| `Article` | 쓰기 메서드의 `@CacheEvict` | `@CacheEvict` 선언 | 호출자가 시작한 트랜잭션에 참여하면 커밋 전 |
| `User` | 하이버네이트가 엔티티 변경 이벤트를 알림 | 없음 | 커밋 후 |
| `User` | 쓰기 코드가 `publishEvent(user)` 호출 | 발행 코드 | 리스너가 커밋 직전에 삭제를 예약하고 커밋 후에 실행 |

"삭제 시도 시점" 은 Redis 삭제가 성공한다는 뜻이 아니다. 실패는 [삭제가 실패했을 때](#삭제가-실패했을-때) 를 본다.

같은 엔티티에 두 방식을 함께 걸면 엔티티 이벤트가 `@CacheEvict` 의 실패를 가려버린다.
그래서 두 방식의 영향을 구분할 수 있게 엔티티를 나눴다. 리스너가 `CacheEvictable` 이 아닌 엔티티를 건너뛰는지는 두 엔티티를 같은 트랜잭션에서 바꾸는 테스트로 확인한다.

## 왜 커밋 전에 지워지는가

`@CacheEvict` 와 `@Transactional` 은 둘 다 우선순위 기본값이 `Integer.MAX_VALUE` 다.
동률일 때의 상대 순서는 Spring이 보장하지 않는다.

이 PoC 에서는 캐시 처리가 트랜잭션 처리를 감싼다. 쓰기 메서드 호출에서 트랜잭션을 새로 시작했다면 안쪽 트랜잭션 처리가 커밋을 끝낸 뒤 캐시를 지운다.
배치만 보면 안전해 보인다. 그런데 이 순서는 **그 메서드가 트랜잭션을 직접 시작할 때만** 성립한다. 파사드가 먼저 트랜잭션을 열었다면 쓰기 메서드가 반환돼도 아직 커밋 전이다.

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

이 경합은 DB 에서 옛 값을 받은 조회가, 커밋 후 `DEL` 이 끝난 **뒤에** 그 값을 `SET` 할 때 생긴다.
커밋 전에 읽은 경우뿐 아니라, 조회 트랜잭션이 이전 스냅샷을 쓰면(MySQL 기본 격리 수준 REPEATABLE READ) 커밋 뒤에 실행한 `SELECT` 도 옛 값을 돌려줄 수 있다.
옛 값의 `SET` 이 `DEL` 보다 먼저 끝나면 삭제에 함께 걸린다. 조회가 새 값을 읽었다면 늦게 적재해도 문제없다.
무효화 시점을 옮기는 것만으로는 닫히지 않는 창이고, 남은 옛 값은 `SET` 시점부터 최대 TTL 동안 보인다.
삭제를 한 번 더 늦춰 하는 방법(지연 이중 삭제)은 조회가 얼마나 걸릴지 미리 알 수 없어 확률만 낮춘다
([비표준 기법](../docs/appendix/non-standard-techniques.md)).
창을 구조적으로 닫으려면 옛 값이 새 키에 닿지 못하게 키에 버전을 붙인다([versioned-cache](../versioned-cache/README.md#늦게-도착한-옛-값이-왜-보이지-않는가)).
이 모듈은 락 없는 writer 를 쓴다. 락 writer 와 `@Cacheable(sync = true)` 를 쓰는 경로에서는 조회와 `SET` 이 같은 락 안에서 일어나고 삭제가 그 락을 기다린다.
옛 값을 읽은 조회가 삭제보다 먼저 락을 잡고 `SET` 이 끝날 때까지 유지하면, `DEL` 은 그 적재가 끝난 뒤 실행된다. 락이 먼저 만료되면 경합이 다시 생긴다.
삭제가 끝난 **뒤에** 락을 잡은 조회가 이전 DB 스냅샷에서 옛 값을 읽어 적재하는 경우는 락으로도 막지 못한다([stampede-guard](../stampede-guard/README.md#락-writer-는-적재-중에-온-삭제를-적재-뒤로-미룬다)).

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

- 하이버네이트가 엔티티 변경 이벤트를 보내면 `JpaEntityEventListener` 가 받는다. 변경된 엔티티가 `CacheEvictable` 을 구현한 경우에만 `onEntityChanged` 를 부른다.
- 쓰기 코드가 `publishEvent(entity)` 를 부르면 Spring 이 엔티티를 `PayloadApplicationEvent` 로 감싼다. 리스너는 담긴 엔티티가 `CacheEvictable` 이면 같은 메서드로 처리한다.
- 신호는 flush 시점이나 커밋 직전에 오지만 지우는 것은 커밋 이후다. 롤백이면 지우지 않는다.
- 한 트랜잭션에서 여러 변경 이벤트가 같은 키를 등록하면 `DEL` 도 그만큼 나간다. 몇 번 지워도 결과가 같으므로 중복을 걸러내지 않는다.
  걸러내려면 트랜잭션별로 지울 키를 모으고, `REQUIRES_NEW` 로 별도 트랜잭션이 열릴 때 각 트랜잭션의 목록을 구분해야 한다.

## 설정

이 모듈에 필요한 것만 직접 선언한다. 다른 모듈과 코드가 겹치는 것은 감수한다.

| 클래스 | 역할 |
|-------|-----|
| `config/CachePolicy` | 캐시 이름·값 타입·TTL. 이 PoC 에서 TTL 을 생략하면 10분 ([TTL 정하기](#ttl-정하기)) |
| `config/CacheConfig` | 캐시 관리자에 정책을 얹고(TTL·직렬화·`SCAN`·정책 없는 캐시 차단·`cache-names` 금지), `CacheEvictListener` 빈과 에러 처리기를 등록 |
| `config/JpaConfig` | `CacheEvictListener` 를 하이버네이트 `EventListenerRegistry` 에 붙인다 |
| `config/ServiceCacheProperties` | `service.cache.clear.scan-batch-size`: 캐시 전체를 비울 때(`Cache.clear()`) 쓰는 `SCAN` 의 배치 크기. 키별 `DEL` 과는 별개다. 전체 비우기를 운영에서 쓴다면 실제 키 수에 가까운 환경에서 완료 시간과 그동안의 Redis 응답 지연을 재서 정한다 |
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
JPA 로 엔티티를 바꾸는 쓰기 경로는 새로 추가해도 빠뜨릴 자리가 없다. 엔티티 이벤트가 생기지 않는 경로는 [새 쓰기 경로를 추가할 때](#새-쓰기-경로를-추가할-때) 를 본다.

## 실행

```bash
./gradlew :spring-cache:cache-invalidation-strategy:write-invalidate:test
./gradlew :spring-cache:cache-invalidation-strategy:write-invalidate:test -Ptestcontainers
```

경합은 스레드 타이밍이 아니라 **바깥 트랜잭션 경계**로 재현한다.
`TransactionTemplate` 이 커밋 시점을 쥐고, 조회는 다른 스레드에서 수행해
호출자의 트랜잭션에 참여하지 않게 한다. 어드바이저 순서에 의존하지 않으므로 결과가 항상 같다.

어드바이저의 상대 순서는 Spring 이 보장하지 않고 버전에 따라 달라질 수 있어 테스트의 기대값에 넣지 않았다.
테스트는 호출자가 시작한 트랜잭션을 기준으로 커밋과 삭제의 순서를 확인한다. 서비스에서 확인할 것은 [운영 가이드](#도입하거나-설정을-바꿀-때-확인할-것) 에 있다.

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
- 커밋 후 Redis 키 삭제가 실패해도 이미 끝난 DB 커밋은 유지되고, 삭제 예외는 호출자에게 전달되지 않는다
- JPA를 거치지 않은 변경을 애플리케이션 이벤트로 알려도 같은 파이프라인이 캐시를 지운다

Redis 장애 항목이 중요하다.
삭제가 실행될 때는 DB 커밋이 이미 끝난 상태다. 삭제는 Spring 트랜잭션 동기화의 `afterCompletion` 에서 실행되고, Spring 은 이 단계에서 밖으로 나온 예외를 기록만 하고 호출자에게 전파하지 않는다.
`AfterCommitEvictor` 는 그 전에 키마다 예외를 잡아, 한 키의 실패가 나머지 키의 삭제를 막지 않게 하고 실패 수를 센다.
그래서 쓰기는 성공하고 옛 캐시 값이 남을 수 있다. 운영 대응은 [삭제가 실패했을 때](#삭제가-실패했을-때) 에 있다.

## 관련 문서

- [docs/invalidation/write-invalidate.md](../docs/invalidation/write-invalidate.md)
- [docs/invalidation/entity-event-invalidate.md](../docs/invalidation/entity-event-invalidate.md)
- [docs/concepts/dual-write.md](../docs/concepts/dual-write.md)
