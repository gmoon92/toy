# Stampede Guard

캐시 키가 비어 있는 순간 같은 키로 조회가 몰리면, 요청마다 DB 를 읽는다. 이것을 cache stampede 라고 한다.
이 모듈은 Spring Cache 의 `@Cacheable(sync = true)` 와 Spring Data Redis 의 락을 사용하는 `RedisCacheWriter` 를 함께 썼을 때
stampede 를 어디까지 막는지, 그리고 어떤 한계가 남는지를 테스트로 확인한다.

## Environment

- Java 21
- Spring Boot 3.5.0 (spring-context 6.2.7, spring-data-redis 3.5.0)
- MySQL 8.4.4
- Redis 7
- Testcontainers 1.21.3

## stampede 는 왜 생기나

이 저장소(`cache-invalidation-strategy`)의 각 캐시 전략 모듈은 Cache-Aside 방식을 사용한다.
데이터를 바꾸면 기존 캐시를 지우기만 하고, 그 뒤 첫 조회 요청이 DB 를 읽어 캐시를 다시 채운다.

그런데 캐시 키가 삭제된 뒤 다시 채워지기 전까지 같은 키 조회가 동시에 들어오면, 요청이 모두 MISS 를 확인하고
각자 DB 를 조회한 뒤 같은 값을 캐시에 저장한다.

```mermaid
sequenceDiagram
    participant R1 as 요청 1
    participant R2 as 요청 2..N
    participant C as Redis
    participant D as MySQL

    Note over C: USER::1 이 막 지워짐
    R1->>C: GET USER::1 → MISS
    R2->>C: GET USER::1 → MISS
    R1->>D: SELECT
    R2->>D: SELECT (N-1 번 더)
    R1->>C: SET USER::1
    R2->>C: SET USER::1 (같은 값을 N-1 번 더)
```

### 언제 생기나

대표적인 경우는 다음과 같다.

| 원인 | 예 |
|-----|---|
| 무효화 직후 | 인기 상품의 가격을 바꿔 캐시를 지웠다 |
| TTL 만료 | 메인 화면 데이터의 TTL 이 끝났다 |
| 캐시 전체 또는 일부가 비었을 때 | 배포에서 캐시 이름이나 키 형식을 바꿨거나, Redis 재시작 뒤 기존 캐시가 복구되지 않았다. 여러 키에서 동시에 MISS 가 날 수 있다([배포·재시작으로 캐시가 비었을 때](#배포재시작으로-캐시가-비었을-때)) |

### 왜 위험한가

평소 캐시가 받아 주던 조회가 한꺼번에 DB 로 간다.
조회 시간이 길수록 DB 커넥션을 오래 점유하고, 커넥션 풀이 고갈되면 이 캐시와 무관한 요청까지 지연된다.
응답 지연으로 타임아웃과 재시도가 생기면 DB 요청은 더 늘어난다.

### 무효화 직후 같은 키의 조회가 몰릴 때

데이터 변경 뒤 캐시를 지우는 구성(같은 저장소의 `write-invalidate`, `after-commit-invalidate`)에서는 다음 조회가 DB 에서 값을 읽어 캐시를 채운다.
인기 키를 자주 지우면, 다시 채우기 전에 여러 요청이 같은 MISS 를 확인할 기회도 늘어난다.
삭제 뒤 조회가 드물거나, 첫 조회가 캐시를 채운 뒤에 다음 요청이 들어오면 중복 조회는 생기지 않는다. 이 모듈은 삭제 직후 같은 키의 조회가 겹치는 경우를 다룬다.

### 비슷하지만 다른 문제

- cache penetration: 원본 DB 에도 없는 값을 반복 조회해 매번 DB 까지 가는 문제
- cache avalanche: 많은 캐시 키가 비슷한 시점에 한꺼번에 만료되거나 캐시 전체가 사라지는 문제

두 문제는 [cache-failure-modes.md](../docs/concepts/cache-failure-modes.md) 에서 비교한다.

## 전략

같은 키에서 캐시 MISS 가 겹치면 한 요청이 DB 에서 값을 읽어 캐시를 채우고, 나머지 요청은 기다렸다가 그 값을 읽는다.
이렇게 같은 키의 동시 조회를 DB 조회 한 번으로 합치는 방식을 single-flight 라고 한다.
이 모듈은 Spring Cache 와 Spring Data Redis 가 제공하는 기능만으로 single-flight 를 구현하며, 동시 적재를 막는 수단으로 Redis 락을 쓴다.
도입 판단은 [운영 가이드](#운영-가이드) 를 본다.

## 운영 가이드

### 언제 도입하나

인기 키가 무효화되거나 만료될 때 중복 조회가 몰려 DB 커넥션 풀이 포화된다면 이 구성을 검토한다.
같은 키의 동시 MISS 가 드물고 DB 에 여유가 있다면 도입을 미뤄도 된다. 락은 대기와 Redis 왕복을 더하는 비용이 있다.
서로 다른 키의 MISS 가 자주 겹치거나 쓰기 응답 지연에 민감한 서비스라면, 캐시 이름 단위 락이 만드는 대기부터 부하 테스트로 확인한다.

### 락 TTL 과 캐시 TTL 정하기

| 값 | 기준 |
|---|---|
| 락 TTL (이 모듈 5초) | 락 획득부터 해제까지 걸리는 시간(락 획득 뒤 캐시 재조회, DB 조회, Redis 저장 모두 포함)을 **부하가 높을 때** 잰다. 적재가 느려져도 락이 먼저 풀리지 않게 여유를 두되, 락을 잡은 인스턴스가 죽었을 때 다른 요청이 그만큼 기다려도 되는지 함께 본다. 적재 중에 락이 만료되면 DB 조회가 겹친다 |
| 요청 타임아웃 | 락 TTL 과 별개다. 응답 시간 예산에서 DB 조회와 Redis 저장 시간을 빼고, 남은 시간 안에 락 대기가 끝나는지 부하 테스트로 확인한다. 응답이 타임아웃돼도 서버 요청 스레드는 락을 계속 기다리며 점유될 수 있으므로, 그 스레드의 대기가 끝나는지도 따로 본다 |
| 캐시 값 TTL | 락과 무관한 별도 설정이다. 값이 얼마나 오래돼도 응답에 쓸 수 있는지, 만료 뒤 다시 채우는 조회를 DB 가 감당하는지로 정한다 |

### 락 확인 간격을 바꿀 때 볼 것

기다리는 요청은 락이 풀렸는지 50ms 마다 Redis 에 묻는다. 간격이 짧으면 해제를 빨리 알아차리는 대신 Redis 명령이 늘어난다.
간격을 조정할 때는 같은 키로 요청이 몰리는 구간에서 다음을 함께 비교한다.

- DB 조회 수와 커넥션 풀 대기 시간
- 읽기·쓰기 응답 지연(p95·p99)과 타임아웃
- Redis 명령량
- DB 조회가 줄었는데 쓰기 응답이 느려졌다면, 커밋 후 캐시 삭제가 락을 기다리는지([아래](#락-writer-는-적재-중에-온-삭제를-적재-뒤로-미룬다))

### 배포·재시작으로 캐시가 비었을 때

이 구성은 같은 키의 중복 조회를 줄일 뿐, 여러 키를 처음 채우는 부하는 줄이지 않는다.
배포에서 캐시 이름이나 키 형식을 바꿨거나 Redis 재시작 뒤 캐시가 복구되지 않으면 여러 키에서 동시에 MISS 가 난다.

- 배포 전: 새 인스턴스가 기존 캐시를 계속 읽을 수 있는지 확인한다. 비운 상태로 시작해야 한다면 여러 키를 동시에 채울 때 DB 커넥션 풀이 버티는지, 트래픽을 단계적으로 늘릴 수 있는지 본다.
- 복구 뒤: 캐시 적중률과 DB 커넥션 풀 대기 시간이 평소 수준으로 돌아오는지 본다.

## 먼저 알아 둘 용어

| 용어 | 뜻 |
|-----|---|
| `RedisCacheWriter` | Spring Data Redis 의 `RedisCache` 가 실제 Redis 읽기·쓰기를 맡기는 객체. 락을 쓰지 않는 방식(기본)과 락을 쓰는 방식으로 만들 수 있다 |
| 락 writer | 락을 쓰는 방식으로 만든 `RedisCacheWriter`. 캐시에 값을 채우거나 캐시를 비우기 전에 Redis 에 락 키를 잡는다 |
| loader | 캐시 MISS 일 때 실제 메서드를 실행해 값을 만드는 콜백 |

## 흐름

### 1. `@Cacheable(sync = true)` 가 호출 방식을 어떻게 바꾸는가

```mermaid
flowchart TD
    Q["@Cacheable 메서드 호출"] --> S{sync?}
    S -->|false 기본| G["cache.get(key)"] --> M{있음?}
    M -->|없음| I[메서드 실행] --> P["cache.put(key, 결과)"]
    M -->|있음| H[반환]
    S -->|true| L["cache.get(key, loader) 한 번"] --> W[RedisCache 가 RedisCacheWriter 에 위임]
    W --> C{캐시 값이 있음?}
    C -->|있음| H
    C -->|없음| K{락 writer?}
    K -->|예| LK["락 획득 후 캐시 재조회. 여전히 MISS 면 loader 실행"]
    K -->|아니오| NL["MISS 를 확인한 요청마다 loader 실행"]
```

`sync = false` 이면 조회(`get`)와 적재(`put`)가 분리되어 있어, 그 사이에 다른 요청도 같은 MISS 를 확인할 수 있다.
`sync = true` 이면 Spring 은 `cache.get(key, loader)` 로 조회와 값 생성을 함께 캐시에 맡긴다.
다만 `sync = true` 자체가 동시 요청을 줄 세우지는 않는다. 동시 적재를 막을지는 캐시 구현체가 정한다.

### 2. 락 writer 와 `@Cacheable(sync = true)` 로 막았을 때

그림은 요청 A 가 `USER::1` 의 캐시 MISS 를 확인한 뒤부터 보여 준다. `USER::1` 은 사용자 1번의 캐시 값 키이고, `USER~lock` 은 `USER` 캐시 전체가 공유하는 락 키다.
A 가 값을 채우는 동안 같은 키로 들어온 B~N 은 락이 풀리기를 기다린 뒤 캐시를 다시 읽는다.

```mermaid
sequenceDiagram
    participant A as 요청 A
    participant B as 요청 B..N
    participant R as Redis
    participant D as MySQL

    A->>R: SET USER~lock NX PX 5000 (락 획득)
    B->>R: GET USER::1 → MISS
    B->>R: EXISTS USER~lock (50ms 간격으로 확인하며 대기)
    A->>D: SELECT (한 번)
    A->>R: SET USER::1
    A->>R: DEL USER~lock
    B->>R: GET USER::1 → HIT
```

`SET ... NX` 는 락 키가 없을 때만 값을 저장하고, `PX 5000` 은 락에 5초 만료를 둔다.
확인 간격 50ms 와 락 만료 5초는 이 모듈의 `CacheConfig` 에서 정한 값이다.

## `sync = true` 만으로는 막히지 않는다

`@Cacheable` 의 `sync` 는 캐시 구현체에 "같은 키의 값 생성을 한 번만 수행해 달라" 고 요청할 뿐, 실제 직렬화를 보장하지 않는다.
Javadoc 도 "the chosen cache provider might not actually support it" 라고 적는다.

| 단계 | 하는 일 | 소스 |
|-----|-------|-----|
| Spring | `sync = true` 면 `Cache#get(key, loader)`, 아니면 `get` 후 `put` | `CacheAspectSupport#executeSynchronized` |
| RedisCache | `get(key, loader)` 를 `RedisCacheWriter` 에 위임 | `RedisCache#get(Object, Callable)` |
| RedisCacheWriter | 락 writer 일 때만 `<캐시 이름>~lock` 을 `SET NX` 로 잡고 적재 | `DefaultRedisCacheWriter#get`, `#doLock` |

따라서 이 모듈의 Redis 구성에서 stampede 를 막으려면 `@Cacheable(sync = true)` 와 락 writer 가 함께 필요하다.

아래 표는 같은 키의 요청 N 건이 모두 첫 저장 전에 MISS 를 확인하고, 첫 적재가 성공하며, 락을 쓰는 경우 그 락이 저장까지 유지되는 상황을 비교한다. 적재 횟수는 loader 실행 횟수다.

| | 락 없는 writer | 락 writer |
|---|---|---|
| `sync` 없음 (`get` → `put`) | N 번 적재 | N 번 적재 |
| `sync = true` (`get(key, loader)`) | N 번 적재 | 1 번 적재 |

이 저장소의 다른 전략 모듈(`ttl-only`, `write-invalidate`, `after-commit-invalidate`, `write-update`)은
락 없는 writer(`nonLockingRedisCacheWriter`)를 쓴다. 그 구성에 `sync = true` 만 더해도 같은 키의 중복 적재는 줄지 않는다.

## 락 writer 의 한계

| 한계 | 문제가 되는 조건과 영향 |
|-----|-----|
| 캐시 이름 단위로 락을 공유한다 | 같은 캐시 이름 아래 여러 키를 동시에 채워야 할 때, 먼저 락을 잡은 키의 적재가 끝날 때까지 다른 키도 기다린다. 캐시 이름이 다르면 공유하지 않는다 |
| 캐시 키 접두사가 락 키에 붙지 않는다 | 두 애플리케이션이 같은 Redis 논리 DB 에서 같은 캐시 이름을 쓰면, 값의 키 접두사가 달라도 같은 락 키를 기다린다. 배포 전에 Redis 접속 대상, DB 번호, 캐시 이름을 함께 확인한다 |
| 기본 설정에서는 락이 자동으로 만료되지 않는다 | `lockingRedisCacheWriter(factory)` 는 `TtlFunction.persistent()` 를 쓴다. 락을 풀기 전에 인스턴스가 종료되어 락 키가 남으면, 그 키를 지울 때까지 해당 캐시의 적재가 멈춘다 |
| 기본 설정에서는 락 대기에 제한 시간이 없다 | 요청 스레드는 락이 풀릴 때까지 확인을 반복한다(`checkAndPotentiallyWaitUntilUnlocked`). 확인 간격은 다시 묻기까지의 시간일 뿐 대기의 상한이 아니다. 장애 때는 그 Redis 논리 DB 에서 `PTTL <캐시 이름>~lock` 을 본다. 양수는 남은 만료 시간(ms), `-2` 는 키 없음, `-1` 은 만료 없음이다. 만료 없는 락이면 같은 락을 쓰는 인스턴스에서 적재나 캐시 전체 삭제가 진행 중인지 확인하고, 락을 잡은 작업이 끝났다고 확인된 경우에만 락 키를 지운 뒤 대기 요청이 재개되는지 본다 |

이 락은 프로세스 내부 락이 아니라 Redis 에 두는 분산 락이다.
여러 인스턴스가 같은 Redis 논리 DB 와 캐시 이름을 쓰면 같은 락을 확인한다. 락이 적재를 마칠 때까지 유지되는 동안 같은 캐시의 다른 적재는 기다리고, 락 확인만큼 Redis 왕복이 늘어난다.

이 모듈의 락은 획득 시점부터 5초 뒤에 만료된다. 만료 뒤 다른 요청이 락을 잡으면 기존 대기 요청은 계속 기다릴 수 있다.
적재가 끝나기 전에 락이 만료되면 다른 요청이 락을 잡아 같은 키를 다시 적재할 수 있다(DB 조회가 겹친다).
먼저 적재를 시작한 요청이 뒤늦게 락을 풀 때는 락 주인을 확인하지 않으므로(`DefaultRedisCacheWriter#doUnlock`), 다른 요청이 새로 잡은 락까지 지울 수 있다.
테스트는 락 TTL 을 적재 시간보다 짧게 잡아 중복 적재를 재현한다.

### 락 writer 는 적재 중에 온 삭제를 적재 뒤로 미룬다

락 writer 는 적재뿐 아니라 삭제(`remove`)도 락이 풀릴 때까지 기다린 뒤 실행한다
(`DefaultRedisCacheWriter#execute` 가 `checkAndPotentiallyWaitUntilUnlocked` 를 먼저 부른다).

```mermaid
sequenceDiagram
    participant L as 적재 요청
    participant W as 쓰기 (커밋 후 삭제)
    participant R as Redis
    participant D as MySQL

    L->>R: 락 획득
    L->>D: SELECT (커밋 전 옛 값)
    W->>D: COMMIT
    W->>R: DEL 시도 → 락이 있어 대기
    L->>R: SET 옛 값 · 락 해제
    W->>R: DEL
    Note over R: 옛 값까지 지워진다
```

[write-invalidate](../write-invalidate/README.md#커밋-이후에-지워도-남는-경합) 가 재현한 "커밋 전에 읽은 옛 값이 삭제보다 늦게 적재되는" 경합에 대해, 이 테스트는 다음 순서를 검증한다.
커밋 전 값을 읽은 `sync = true` 적재가 같은 캐시의 락을 쥔 상태에서, 커밋 후 삭제가 락을 확인하고 기다린다. 락이 저장까지 유지되면 기다리던 삭제가 뒤이어 그 값을 지운다.
옛 값이 저장된 순간부터 `DEL` 이 실행되기 전까지는 캐시 조회가 그 값을 돌려줄 수 있다.
삭제는 락을 잡지 않고 락이 사라지기를 기다릴 뿐이다. 락이 먼저 만료되거나, 적재가 `get` 과 `put` 으로 나뉘거나, 락 없는 writer 를 쓰면 삭제가 저장보다 먼저 끝나 옛 값이 남을 수 있다.

대가도 있다.

| 대가 | 내용 |
|-----|-----|
| 삭제가 락을 기다린다 | 쓰기 요청 스레드가 커밋 후 삭제를 직접 실행하면, 삭제가 락을 기다린 시간만큼 그 요청의 응답도 늦어진다. 삭제를 별도 작업으로 돌리면 그 작업의 완료가 늦어진다 |
| 락이 저장까지 유지될 때만 | 적재가 락 TTL 보다 길면 락이 먼저 풀려 삭제가 끼어들고, 옛 값이 다시 남을 수 있다 |
| 만료 없는 락은 삭제도 붙잡는다 | 락에 만료가 없고 적재 인스턴스가 락을 풀기 전에 죽으면, 락 키를 지울 때까지 삭제도 기다린다 |
| `sync = true` 경로만 해당 | 락은 `get(key, loader)` 에서만 잡힌다. `sync` 없이 `get` 후 `put` 하면 삭제를 미룰 락이 없다 |

이 모듈에는 무효화 코드가 없으므로 writer 수준(`CacheStampedeTest`)에서 확인한다.

## 한계를 줄이는 대책

아래 대책은 이 모듈에 구현하지 않았다. 원리와 흐름, 구현 포인트는 개념 문서에서 설명한다.

| 문제 | 대책 | 더 알아보기 |
|-----|-----|----------|
| 서로 다른 키가 같은 캐시 이름의 락을 기다린다 | 서로 다른 키의 MISS 가 자주 겹치면 키 단위 분산 락을 검토한다 | [키 단위 락 구현 포인트](../docs/concepts/stampede.md#키-단위-락-구현-포인트) |
| 락 대기가 요청의 응답 시간 예산을 넘긴다 | 대기를 끝낼 시점과 그 뒤 응답 방식을 정한다. DB 직접 조회로 넘긴다면 대기하던 요청이 한꺼번에 몰려도 DB 가 버티도록 조회 동시성에 제한을 둔다 | [키 단위 락 구현 포인트](../docs/concepts/stampede.md#키-단위-락-구현-포인트) |
| 같은 캐시 이름을 쓰는 다른 애플리케이션과 락이 충돌한다 | 캐시 이름에 애플리케이션 식별자를 넣는다 | [락 writer 의 한계와 대책](../docs/concepts/stampede.md#락-writer-의-한계와-대책) |
| TTL 만료 시점에 동시 MISS 가 발생한다 | 만료 전에 일부 요청이 확률적으로 캐시를 미리 갱신하는 XFetch | [XFetch](../docs/concepts/stampede.md#probabilistic-early-expiration-xfetch) |
| TTL 만료 뒤 새 값이 준비될 때까지 응답이 지연된다 | 만료된 기존 값을 먼저 돌려주고 백그라운드에서 갱신하는 SWR | [Stale-While-Revalidate](../docs/concepts/stampede.md#stale-while-revalidate) |

XFetch 와 SWR 은 TTL 만료에 대비하는 방법이다. 둘 다 아직 남아 있는 값을 이용하는데,
무효화로 키를 삭제하면 재사용할 기존 캐시 값이 남아 있지 않다.
키가 삭제된 직후의 동시 MISS 에는 single-flight 가 직접적인 대응책이다.

## 구성

| 클래스 | 역할 |
|-------|-----|
| `config/CacheConfig` | 락이 풀렸는지 50ms 마다 확인하고 락 TTL 을 5초로 두는 `RedisCacheWriter` 를 캐시 관리자에 설정한다. 캐시 전체 삭제에는 `SCAN` 을 쓴다 ([운영 가이드](#락-확인-간격을-바꿀-때-볼-것)) |
| `user/UserQueryService` | `@Cacheable(sync = true)` 로 사용자를 조회한다 |
| `user/UserCommandService` | 사용자 등록만 한다. 이 모듈의 검증 대상은 조회 흐름이라 무효화 로직은 두지 않는다 |

## 테스트가 고정한 동작

`CacheStampedeTest` 는 Spring 서비스 없이 `RedisCache` 와 `RedisCacheWriter` 를 직접 호출한다.
같은 키의 중복 적재를 비교하는 행에서는 값을 만드는 콜백(`loader`)에 0.5초 지연을 넣고 요청 8개를 동시에 보낸다. 표의 "적재" 는 그 가운데 값을 새로 만든 횟수다.
서로 다른 키의 대기, 락 만료, 적재와 삭제가 겹치는 순서는 각자 별도 시나리오로 확인한다.

| 상황 | 결과 |
|-----|-----|
| 락 없는 writer + `get(key, loader)` | 8 번 적재 |
| 락 writer + `get` → `put` | 8 번 적재 |
| 락 writer + `get(key, loader)` | 1 번 적재 |
| 락 writer, 같은 캐시 이름의 한 키가 적재 중 | 기존 키의 적재가 끝날 때까지 다른 키의 적재도 시작되지 않는다 |
| 락 writer, key-prefix 만 다른 두 캐시 관리자 | 캐시 이름이 같으면 서로의 적재를 막는다 |
| 기본 구성의 락 writer | 락 키의 TTL 이 -1 (만료 없음) |
| 락 writer, 락 TTL 이 적재 시간보다 짧음 | 적재 중에 락이 풀려 2 번 이상 적재 |
| 락 없는 writer, 적재 중에 삭제 | 삭제가 바로 끝나고 그 뒤에 적재된 옛 값이 남는다 |
| 락 writer, 적재 중에 삭제 | 삭제가 적재 뒤로 밀려 옛 값까지 지운다 |

key-prefix 만 다른 두 캐시 관리자 테스트는, 같은 Redis 를 쓰는 두 애플리케이션이 캐시 이름만 같을 때 락 키가 충돌하는 상황을 재현한다.

`UserQueryServiceTest` 는 실제 서비스(`UserQueryService`)를 거치는 시나리오다.

| 상황 | 결과 |
|-----|-----|
| 테스트가 캐시를 직접 비운 직후 같은 사용자 조회 8건 | DB 는 한 번만 읽고, 모두 같은 값을 받는다 |

writer 를 락 없는 방식으로 바꾸거나 `sync = true` 를 지우면, DB 조회 1회를 확인하는 테스트(`readsDatabaseOnce`)가 실패한다.

캐시 전체 삭제도 같은 락을 잡는다. `CacheConfigTest` 는 이때 잡는 락에도 설정한 TTL 이 적용되는지 확인한다.

## 실행

```bash
./gradlew :spring-cache:cache-invalidation-strategy:stampede-guard:test
./gradlew :spring-cache:cache-invalidation-strategy:stampede-guard:test -Ptestcontainers
```

첫 번째 명령은 로컬 공유 DB·Redis(`_settings/docker/docker-compose.yml`)를 쓴다.
`-Ptestcontainers` 를 붙이면 테스트용 DB·Redis 컨테이너를 띄우고, 테스트가 그 컨테이너의 접속 정보를 쓰도록 바꿔 실행한다.

## 더 알아보기

- [docs/concepts/stampede.md](../docs/concepts/stampede.md): single-flight, XFetch, SWR 의 원리와 구현 포인트
- [docs/concepts/cache-failure-modes.md](../docs/concepts/cache-failure-modes.md): stampede, penetration, avalanche 구분
- [Redis - Cache-aside](https://redis.io/docs/latest/develop/use-cases/cache-aside/)
- [Vattani et al., Optimal Probabilistic Cache Stampede Prevention, VLDB 2015](http://www.vldb.org/pvldb/vol8/p886-vattani.pdf)
- [RFC 5861 - stale-while-revalidate](https://www.rfc-editor.org/rfc/rfc5861.html)
