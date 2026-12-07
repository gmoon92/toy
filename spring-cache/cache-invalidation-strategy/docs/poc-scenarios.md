# PoC 시나리오

Redis 기능 데모가 아니라 **Cache Consistency Lab**으로 구성한다.
모든 전략이 동일한 API·DB 스키마를 쓰고 무효화 구현만 다르게 한다.

```text
GET  /users/{id}
PUT  /users/{id}
```

## 시나리오

| # | 모듈 | 검증할 명제 | 필요 인프라 | 상태 |
|---|-----|-----------|-----------|-----|
| 1 | `ttl-only` | stale window의 상한이 TTL과 일치한다 | Redis, MySQL | 완료 |
| 2 | `write-invalidate` | 커밋 전 무효화는 stale을 고착시키고, 커밋 후 무효화는 그러지 않는다. 다만 커밋 전에 읽은 값이 삭제보다 늦게 적재되는 경합은 남는다 | Redis, MySQL | 완료 |
| 3 | `after-commit-invalidate` | `@TransactionalEventListener(AFTER_COMMIT)`가 같은 보장을 선언적으로 제공하고, 트랜잭션 없는 경로에서 조용히 누락된다 | Redis, MySQL | 완료 |
| 4 | `entity-event-invalidate` | 무효화가 메서드 선언이 아니라 엔티티 변경에서 파생되고, 벌크 연산에서는 누락된다 | Redis, MySQL | 완료 |
| 5 | `write-update` | 롤백 시 DB와 캐시가 어긋나고, 커밋 전 값이 캐시로 노출되며, 동시 쓰기의 적재 순서가 뒤집혀도 어긋난다 | Redis, MySQL | 완료 |
| 6 | `stampede-guard` | 무효화 직후 동시 MISS 는 요청마다 DB 를 읽고, Spring 기본 대응은 락 writer 와 함께일 때만 막는다 | Redis, MySQL | 완료 |
| 7 | `outbox-invalidate` | 앱이 죽어도 무효화가 복구된다 | + RabbitMQ | 완료 |
| 8 | `cdc-invalidate` | 벌크 UPDATE도 무효화된다 | + Debezium, Kafka | 예정 |
| 9 | `versioned-cache` | 데이터 버전은 같은 묶음의 캐시(단건·목록 페이지)를 키를 몰라도 한 번에 무효화하고 늦게 적재된 옛 값도 숨긴다. 배포 버전 접두사는 새 배포가 이전 값을 읽지 않게 한다 | Redis, MySQL | 완료 |
| 10 | `event-driven-invalidate` | 서버마다 둔 로컬 캐시는 한 서버의 삭제가 다른 서버에 닿지 않는다. 커밋 후 pub/sub 방송이 이를 메우지만 구독이 끊긴 동안의 방송은 사라지므로, 다시 구독할 때 로컬 캐시를 비우고 나머지 유실은 로컬 TTL 이 상한이다 | Redis, MySQL | 완료 |

2번 모듈이 `@CacheEvict`와 Hibernate 엔티티 이벤트(flush 시점 `POST_*` 로 받아 커밋 후 삭제)를 **한 모듈에 나란히** 담는다.
따라서 4번은 별도 모듈 없이 2번 모듈이 검증한다.

`_settings/docker/docker-compose.yml` 기준으로 1~6, 9, 10 은 현재 컨테이너(redis, mysql)로 바로 가능하다.
7은 rabbitmq를 쓰고, 8은 Debezium·Kafka 추가가 필요하다.

## 구현 순서

```mermaid
flowchart LR
    T[ttl-only] --> W[write-invalidate]
    W --> A[after-commit-invalidate]
    A --> E[entity-event-invalidate]
    E --> U[write-update]
    U --> S[stampede-guard]
    S --> O[outbox-invalidate]
    O --> V[versioned-cache]
    V --> D[event-driven-invalidate]
```

**2번을 3번보다 먼저** 만든다.
순진한 버전의 실패를 먼저 봐야 `@TransactionalEventListener`가 왜 필요한지 설득력을 갖는다.

## 측정 지표

지표 정의는 [concepts/metrics.md](concepts/metrics.md) 단일 출처를 따른다.

| 지표 | 수집 방법 |
|-----|---------|
| DB Query Count | Hibernate `Statistics.getPrepareStatementCount()` |
| Cache DEL Count | 미구현 — 측정 시작 시 Micrometer |
| Invalidation Failure | 미구현 — 측정 시작 시 Micrometer |
| Stale Read Count | 조회 결과와 DB 최신값을 대조하는 검증 컴포넌트 |
| Invalidation Lag | commit 타임스탬프와 DEL 타임스탬프의 차이 |

## 결과 기록

> 아래 표는 **측정 후 채운다.** 실행 전에 추정치를 기입하지 않는다.

측정 조건을 함께 기록한다.

```text
측정 일시    :
실행 환경    : OS / JDK / Spring Boot / Redis / MySQL 버전
요청 수      :
동시성       :
Read : Write :
TTL          :
```

| 시나리오 | DB Query | Cache DEL | Stale Read | Invalidation Lag P99 | Response P99 |
|---------|---------|----------|-----------|--------------------|-------------|
| ttl-only | | | | 해당 없음 | |
| write-invalidate | | | | | |
| after-commit-invalidate | | | | | |
| entity-event-invalidate | | | | | |
| write-update | | | | | |
| stampede-guard | | | | | |
| outbox-invalidate | | | | | |
| versioned-cache | | | | | |

측정하지 않은 항목은 빈칸이 아니라 `미측정`으로 기록한다.
효과가 없었던 경우도 그대로 기록한다.
