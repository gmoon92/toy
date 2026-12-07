# Outbox Invalidate

데이터를 변경할 때, 같은 트랜잭션에서 삭제할 캐시 키를 DB 테이블에 함께 기록한다.
삭제 지시가 DB 에 남으므로, 커밋 직후 애플리케이션이 종료되거나 Redis 가 잠시 응답하지 않아도 나중에 그 지시를 실행해 캐시를 삭제할 수 있다.
이 모듈은 이 방식(transactional outbox)이 무엇을 복구하고 무엇을 여전히 놓치는지를 테스트로 확인한다.

## Environment

- Java 21
- Spring Boot 3.5.0 (spring-context 6.2.7, spring-amqp 3.2)
- MySQL 8.4.4
- Redis 7
- RabbitMQ 4
- Testcontainers 1.21.3

## 왜 필요한가

이 저장소의 전략 모듈은 데이터를 바꾸면 관련 캐시를 지운다.
그중 [after-commit-invalidate](../after-commit-invalidate/README.md) 는 트랜잭션이 커밋되면 실행할 작업을 애플리케이션 메모리에 등록해 두고,
커밋 직후 같은 프로세스에서 Redis `DEL` 을 보낸다.
어떤 캐시 키를 지워야 하는지는 메모리에만 있으므로, 프로세스가 종료되면 그 정보도 함께 사라진다.

```mermaid
sequenceDiagram
    participant A as 애플리케이션
    participant D as MySQL
    participant C as Redis

    A->>D: UPDATE users
    A->>D: COMMIT
    Note over A: 커밋 직후 프로세스가 종료되거나 Redis 장애로 삭제에 실패
    A--xC: DEL USER::1
    Note over C: 기존 값이 캐시에 있었다면 만료 시간(TTL)까지 남는다
```

DB 데이터를 바꾸고 Redis 캐시를 지우는 일은 서로 다른 저장소에 대한 쓰기(dual write)다. 두 작업을 하나의 트랜잭션으로 묶을 수 없으므로, DB 커밋은 성공해도 Redis 캐시 삭제는 실패할 수 있다.
메모리에 등록한 작업으로 지우는 방식은 이 실패를 기록해 둘 곳이 없다.
after-commit-invalidate 의 테스트도 Redis 장애가 나면 DB 변경은 커밋되지만 캐시 삭제는 실패하고, 데이터 변경을 요청한 쪽에는 이 실패가 전달되지 않는 것을 확인한다.

## 전략

데이터 변경과 캐시 삭제 지시를 같은 DB 트랜잭션에 기록한다. 둘은 함께 커밋되거나 함께 롤백된다.
릴레이는 커밋된 지시를 주기적으로 읽어 RabbitMQ 에 보내고, 메시지를 받은 소비자는 Redis 에서 해당 키를 지운다.
적용 판단은 [운영 가이드](#운영-가이드) 를 본다.

## 먼저 알아 둘 용어

| 용어 | 뜻 |
|-----|---|
| outbox | 커밋된 뒤 밖으로 보낼 메시지를 담아 두는 테이블. 이 모듈에서는 `pending_eviction` 이다 |
| 릴레이 | outbox 테이블의 행을 주기적으로 읽어 메시지 브로커(RabbitMQ)로 보내는 작업 (`EvictionRelay`) |
| 소비자 | 브로커에서 메시지를 받아 Redis 캐시를 지우는 리스너 (`CacheEvictor`) |
| 발행 확인 | 브로커가 발행을 처리했다고 보내는 응답(publisher confirm). 릴레이는 이 응답을 받은 뒤에만 행을 지운다. 대상 큐가 없어 메시지가 버려져도 응답은 오므로, 복구까지 이어지려면 지시가 큐에 라우팅되고 소비자가 처리할 때까지 남아 있어야 한다. 이 모듈은 큐를 durable 로 선언하고, Spring AMQP 는 메시지를 기본으로 영속 전송한다 |
| at-least-once | 메시지가 한 번 이상 전달될 수 있는 방식. 이 모듈에서는 릴레이가 같은 삭제 지시를 RabbitMQ 에 다시 보낼 수 있어, 소비자가 같은 지시를 여러 번 처리할 수 있다 |
| 캐시 정책 | 캐시 이름과 TTL 을 정한 선언 (`CachePolicy`). 삭제 지시는 정책(`USER`)과 키(`1`)로 이루어지고, Redis 에서는 `USER::1` 키가 된다 |

## 흐름

```mermaid
sequenceDiagram
    participant W as UserCommandService
    participant D as MySQL
    participant L as EvictionRelay
    participant B as RabbitMQ
    participant E as CacheEvictor
    participant C as Redis

    W->>D: UPDATE users
    W->>D: INSERT pending_eviction (USER, 1)
    W->>D: COMMIT
    Note over L: relay-interval 마다 실행
    L->>D: SELECT pending_eviction
    L->>B: 지시 전송
    B-->>L: 발행 확인
    L->>D: DELETE pending_eviction, COMMIT
    B->>E: 지시 전달
    E->>C: DEL USER::1
    E-->>B: ack
```

1. `UserCommandService` 가 사용자 데이터를 바꾸고, 같은 트랜잭션에서 `EvictionOutbox#record` 로 캐시 정책(`USER`)과 키(`1`)를 `pending_eviction` 에 기록한다.
2. `EvictionRelay` 가 `service.cache.outbox.relay-interval` 마다 대기 행을 읽어 RabbitMQ 로 보낸다. 브로커의 발행 확인을 받은 뒤 행을 지운다.
3. `CacheEvictor` 가 메시지를 받아 Redis 에서 `USER::1` 을 지운다. 삭제에 성공하면 RabbitMQ 에 처리 완료 응답(`ack`)을 보낸다. Redis 삭제에 실패하면 메시지를 큐로 돌려보내 다시 받는다(캐시 이름이 정책에 없으면 다시 받아도 소용없으므로 버린다).

## 단계별 장애와 결과

| 장애 지점 | 결과 |
|---------|-----|
| 커밋 전에 죽음 | 데이터 변경과 삭제 지시가 함께 롤백된다. 데이터가 바뀌지 않았으므로 캐시를 지울 필요도 없다 |
| 커밋 후, 릴레이 전에 죽음 | 지시가 테이블에 남는다. 재기동한 릴레이가 보낸다 |
| 릴레이가 보낼 때 브로커가 죽어 있음 | 예외로 릴레이 트랜잭션이 롤백되어 행이 남는다. 다음 주기에 다시 보낸다 |
| 브로커가 받은 뒤, 행 삭제를 커밋하기 전에 죽음 | 행이 남아 같은 지시를 한 번 더 보낸다 |
| 소비자가 처리하는 중 Redis 가 실패함 | 메시지가 큐로 돌아가 다시 전달된다 |
| 메시지의 캐시 이름이 소비자 정책에 없음 | 소비자가 메시지를 버린다. 이 지시로는 Redis 키를 지우지 못한다 |

## 운영 가이드

### 언제 쓰나

커밋 직후 프로세스가 종료되거나 Redis 에 일시 장애가 생겨도 삭제를 다시 시도해야 하고, 그동안 옛 값이 조회되는 것을 허용할 수 있다면 이 전략을 고려한다.
커밋 직후부터 최신 값이 보여야 하는 조회에는 이 전략만으로 충분하지 않다. 커밋 뒤 다음 릴레이 실행을 기다리고, 소비자가 지시를 받아 Redis 키를 지우기까지 시간이 걸린다.
TTL 만으로도 허용 시간 안에 옛 값이 사라진다면, RabbitMQ 와 릴레이를 더 운영할 만큼 삭제 복구가 중요한지 먼저 판단한다.

### TTL 과 릴레이 주기 정하기

| 값 | 기준 |
|---|---|
| 캐시 TTL | 캐시 값이 **저장된 시점부터** 만료까지의 시간이다. 삭제 지시가 늦거나 빠지면 옛 값이 그만큼 남는다. 커밋 뒤 옛 값이 다시 저장될 수 있다면, 커밋부터 마지막 재저장까지의 **최대** 지연과 TTL 의 합이 허용 시간 안인지 본다. 그 지연에 상한을 둘 수 없다면 TTL 만으로 커밋 기준 허용 시간을 보장하지 못한다. 캐시별 허용 시간을 정하고 TTL 을 줄였을 때 늘어나는 DB 조회를 함께 잰다 |
| `service.cache.outbox.relay-interval` | 정상 부하에서 커밋부터 Redis 삭제까지의 목표 시간을 정하고, 대기 행 조회·발행 확인·큐 대기·소비자 처리 시간을 감안해 초깃값을 잡는다. 삭제 지연은 같은 지시의 DB 커밋 완료 시각과 소비자의 Redis 삭제 성공 시각을 이어서 잰다(`recorded_at` 이나 발행 확인 시각만으로는 이 구간을 잴 수 없다). 주기를 줄이면 `pending_eviction` 조회가 잦아지므로, 실제 쓰기 부하에서 이 지연과 DB 부하를 함께 보며 조정한다. 테스트의 1시간은 검증할 시점에 릴레이를 직접 실행하려는 값이다 |

### 배포 전에 확인할 것

- `pending_eviction` 테이블이 준비됐는지, 릴레이가 발행 확인을 받는지, 소비자가 큐를 구독하는지
- 순차 배포 중 구버전과 신버전이 서로 보낸 메시지의 형식과 캐시 이름을 처리할 수 있는지. 신버전에만 있는 캐시 이름을 구버전 소비자가 받으면 버린다

### 삭제가 늦어질 때 점검 순서

이 모듈은 지표를 내지 않는다. 운영에서는 아래를 지표나 조회로 볼 수 있게 한다.

1. DB: 대기 건수와 가장 오래된 행의 대기 시간. `SELECT COUNT(*), MIN(recorded_at) FROM pending_eviction;`
2. 릴레이: 발행 확인 실패(릴레이 트랜잭션 롤백) 횟수
3. RabbitMQ: 전달 대기 건수(`Ready`)와 전달 뒤 처리 완료 응답을 기다리는 건수(`Unacked`)를 함께 본다. Redis 장애가 의심되면 같은 시간대의 재전달 추이(`Redelivered`)를 본다
4. 소비자: Redis 삭제 실패, 정책에 없는 캐시 이름으로 버린 메시지 수

복구는 지시가 어디서 멈췄는지에 따라 다르다.

- 대기 행이 남아 있으면: 브로커 연결과 라우팅을 확인한 뒤 릴레이가 다시 발행하는지 본다.
- 큐에 메시지가 남아 있으면: Redis 연결과 소비자를 복구한 뒤 삭제가 재개되는지 본다.
- 라우팅 실패나 정책 불일치로 지시가 사라졌다면: DB 와 큐에 적체가 없어도 캐시는 남는다. 원인을 고친 뒤 영향받은 키를 찾아 다시 지운다.

복구 뒤에는 대기 행과 큐 적체가 줄고 Redis 삭제가 성공하는지, 커밋부터 삭제까지 걸리는 시간이 정상 범위로 돌아왔는지 본다.

## 같은 지시를 두 번 보내도 되는 이유

릴레이는 브로커가 받은 뒤 행을 지우기 전에 죽으면 같은 지시를 다시 보낸다. 이 모듈은 이 중복을 걸러 내지 않는다.
삭제 지시에는 캐시 값이 없으므로, 같은 지시를 다시 처리해도 옛 값이 복원되지 않는다.

이미 삭제된 키를 다시 삭제해도 이전 값이 복원되지는 않는다. 그 사이 캐시에 값이 다시 저장되었다면 그 값도 삭제되므로,
다음 조회에서 캐시 미스(MISS)가 나 DB 에서 값을 다시 읽는다.
삭제 지시가 늦게 도착하거나 전달 순서가 바뀌어도 이전 값을 되살리지는 않는다. 삭제 지시에는 캐시 값이 들어 있지 않기 때문이다.

반면 [write-update](../write-update/README.md) 처럼 캐시 값을 직접 갱신하는 방식에서는 메시지의 중복 전달이나 순서 역전으로 이전 값이 다시 저장될 수 있다.
그 방식이라면 메시지 중복과 처리 순서를 따로 관리해야 한다.

## 트랜잭션이 없으면 기록을 거부한다

`EvictionOutbox#record` 는 `@Transactional(propagation = MANDATORY)` 다. 열린 트랜잭션이 없으면 `IllegalTransactionStateException` 을 던진다.

데이터 변경과 삭제 지시를 별도 트랜잭션으로 처리하면, 데이터 변경이 커밋된 뒤 지시를 기록하기 전에 애플리케이션이 종료될 수 있다.
이 경우 변경된 데이터는 남지만 캐시 삭제 지시는 기록되지 않는다. 그래서 같은 트랜잭션 안에서만 기록을 허용한다.

after-commit-invalidate 는 트랜잭션 없이 이벤트를 발행하면 이벤트를 조용히 버리고 DB 만 바꾼다.
이 모듈은 쓰기 자체를 실패시켜 호출자가 바로 알게 한다.

## 보장하는 것

| 상황 | 결과 |
|-----|-----|
| 변경 커밋 | 지울 키가 같은 트랜잭션으로 `pending_eviction` 에 남는다 (등록·수정·삭제 모두) |
| 변경 롤백 | 지시도 남지 않는다 |
| 커밋 직후, 릴레이가 발행하기 전에 애플리케이션이 죽음 | 지시가 DB 에 남고, 재기동한 릴레이가 다시 보낸다. 메시지가 대상 큐에 라우팅되고 소비자가 Redis 삭제에 성공해야 캐시가 지워진다. 라우팅되지 않은 메시지의 발행 확인을 받고 대기 행을 지우면 그 지시는 다시 보낼 수 없다(막으려면 `mandatory` 발행과 반환 콜백으로 라우팅 실패를 잡는다) |
| 브로커 장애 | 지시를 지우지 않고 다음 주기에 보낸다 |
| Redis 일시 장애 | 삭제에 실패한 메시지를 다시 전달받아 재시도한다. Redis 가 복구되면 캐시가 지워진다 |
| 중복 전달 | 같은 삭제 지시가 다시 와도 옛 값을 캐시에 써 넣지는 않는다. 그사이 다시 채워진 캐시 값은 두 번째 삭제로 지워질 수 있고, 다시 채워지기 전의 조회는 DB 를 읽는다 |

## 보장하지 않는 것

삭제 지시가 사라지지 않게 하는 것과 캐시를 즉시 삭제하는 것은 별개다. 다음 상황에서는 삭제가 늦어지거나 같은 작업이 여러 번 일어난다.

| 상황 | 이 모듈의 동작 |
|-----|-------------|
| 캐시 삭제 지연 | 릴레이가 실행되기 전까지 기존 캐시 값이 남아 있을 수 있다. 정상일 때도 `relay-interval` 주기에 따른 대기와 브로커 전달·소비자 처리 시간이 더해지고, 장애가 나면 삭제가 더 늦어진다 |
| 쓰기 경로에서 삭제 지시 누락 | 일반 서비스 메서드든 벌크 UPDATE·직접 SQL 이든, 데이터 변경과 같은 트랜잭션에서 `record` 를 불러야 지시가 남는다. 적용할 때는 서비스 API 외에 배치, 운영 스크립트, 다른 서비스가 같은 테이블을 바꾸는지 확인한다 |
| Redis 장애 중 반복 재시도 | 삭제가 실패하면 소비자는 메시지를 즉시 큐로 돌려보내므로, Redis 장애가 이어지면 같은 지시가 짧은 간격으로 재전달된다. 이 모듈에는 재시도 간격·한도 설정이 없다. 필요하면 따로 구현하고, 한도에 도달한 메시지를 보관할 dead-letter 큐를 구성한다 |
| 다중 릴레이 실행 | 여러 인스턴스가 같은 대기 행을 지워지기 전에 읽으면 같은 지시를 중복 발행한다(`SELECT ... FOR UPDATE SKIP LOCKED` 나 리더 선출로 막는다). 단일 릴레이에서도 발행 확인 뒤 행 삭제가 커밋되기 전에 실패하면 다시 보낸다 |
| 브로커 응답 대기 중 트랜잭션 유지 | 릴레이는 발행 확인을 받을 때까지 DB 트랜잭션을 열어 둔다. 브로커 응답이 느려지면 트랜잭션과 DB 연결을 오래 잡으므로, 발행 확인 시간과 DB 연결 풀 사용량을 함께 본다 |
| 삭제 뒤 옛 값이 다시 캐시됨 | 캐시 MISS 로 DB 를 조회한 요청이 옛 값을 읽고(커밋 전 조회, 또는 커밋 뒤에도 변경 전 스냅샷을 쓰는 조회), 소비자가 키를 지운 **뒤에** 그 값을 저장하면 만료될 때까지 조회된다. 삭제 전에 저장을 끝냈다면 뒤이은 삭제가 함께 지운다. 삭제를 커밋 뒤에 하는 모든 방식에 공통이고, [write-invalidate 의 경합 테스트](../write-invalidate/README.md#커밋-이후에-지워도-남는-경합) 가 재현한다 |

outbox 는 삭제 지시를 DB 변경과 함께 커밋해 dual write 의 한쪽만 성공하는 문제를 줄이지만, 실제 캐시 삭제가 끝나는 시간을 앞당기지는 않는다.

삭제 지시 누락과 JPA 밖의 변경은 DB 변경 로그에서 데이터 변경을 감지하는 CDC(Change Data Capture) 방식으로 다룰 수 있다.
[cdc-invalidate](../docs/invalidation/cdc-invalidate.md) 는 애플리케이션이 삭제 지시를 직접 기록하지 않는 방식을 설명한다.

## 테스트가 고정한 동작

테스트는 프로세스를 실제로 종료하지 않는다. "커밋 직후 죽어 릴레이가 돌지 않은 상태" 는 릴레이를 호출하지 않는 것으로 만든다.
릴레이는 메모리에 처리 상태를 두지 않고 DB 의 대기 행만 읽는다. 그래서 프로세스를 재기동하지 않고도, 재기동 후 릴레이가 남아 있는 지시를 읽는 상황을 검증할 수 있다.
테스트 설정은 `relay-interval` 을 1시간으로 두어 릴레이의 자동 실행을 막고, 검증이 필요한 시점에 테스트가 직접 호출한다.

`EvictionOutboxTest` — 지시 기록

| 상황 | 결과 |
|-----|-----|
| 수정·삭제·등록이 커밋됨 | 지울 키가 대기 행으로 남는다 |
| 바깥 트랜잭션이 롤백됨 | 대기 행이 남지 않는다 |
| 트랜잭션 없이 `record` 호출 | `IllegalTransactionStateException` |

`EvictionRelayTest` — 릴레이부터 캐시 삭제까지

| 상황 | 결과 |
|-----|-----|
| 커밋 후 릴레이가 돌지 않음 | 캐시에는 이전 값, DB 에는 지시가 남아 있다 |
| 릴레이 실행 | 캐시가 지워지고 대기 행이 비워진다 |
| 브로커 연결 실패 | 대기 행이 유지되고, 다음 릴레이 실행에서 다시 보내 캐시가 지워진다 |
| 보낸 뒤 행 삭제가 롤백됨 | 같은 지시를 다시 보내고, 최종 조회 값은 최신이다 |

`CacheEvictorTest` — 소비자

| 상황 | 결과 |
|-----|-----|
| 소비자의 캐시 삭제가 한 번 실패 | 실패한 메시지를 다시 전달받아 캐시를 지운다 |
| 정책에 없는 캐시 | 한 번만 받고 버린다 |

테스트는 `CacheManager` 와 `RabbitTemplate` 에 Mockito spy 를 적용해 캐시 삭제와 메시지 발행 경로에서 실패를 일으키고, 실패한 지시가 남거나 다시 전달되는지 확인한다.
실제 Redis·RabbitMQ 를 내렸다 올렸을 때 복구에 걸리는 시간과 적체가 풀리는 속도는 운영 환경에서 따로 확인할 항목이다.
Spring 은 테스트마다 spy 설정이 다르면 애플리케이션 컨텍스트를 따로 만든다. 그러면 컨텍스트마다 RabbitMQ 소비자가 등록되어 같은 큐의 메시지를 나누어 받고,
장애를 재현하지 않은 쪽 소비자가 메시지를 가져갈 수 있다.
이를 막기 위해 모든 통합 테스트가 `OutboxIntegrationTest` 애노테이션으로 같은 spy 설정을 쓴다.

## 구성

| 클래스 | 역할 |
|-------|-----|
| `cache/EvictionOutbox` | 쓰기 트랜잭션 안에서 지울 키를 `pending_eviction` 에 적는다 |
| `cache/PendingEviction` | outbox 테이블의 한 행. 캐시 정책과 키 |
| `cache/EvictionRelay` | 대기 행을 브로커로 보내고, 발행 확인 뒤 행을 지운다 |
| `cache/CacheEvictor` | `@RabbitListener` 로 지시를 받아 캐시를 지운다 |
| `config/MessagingConfig` | durable 큐, JSON 메시지 변환기 |
| `config/RelayConfig` | 릴레이를 `relay-interval` 마다 실행한다 |
| `config/ServiceCacheProperties` | `service.cache.clear.*`, `service.cache.outbox.*` |
| `config/CacheConfig`, `config/CachePolicy` | 캐시 이름과 TTL 을 설정한다. 형식은 [ttl-only 의 설정 절](../ttl-only/README.md#설정), 값을 정하는 기준은 [운영 가이드](#ttl-과-릴레이-주기-정하기) |

## 실행

환경에 따라 두 방식 중 하나를 고른다.

```bash
# 로컬: docker compose 로 MySQL·Redis·RabbitMQ 를 띄운 뒤 실행
docker compose -f _settings/docker/docker-compose.yml up -d mysql redis rabbitmq
./gradlew :spring-cache:cache-invalidation-strategy:outbox-invalidate:test

# Testcontainers: 테스트가 컨테이너를 직접 띄워 실행
./gradlew :spring-cache:cache-invalidation-strategy:outbox-invalidate:test -Ptestcontainers
```

RabbitMQ 컨테이너는 이 모듈만 쓰므로 공용 테스트 모듈이 아니라 이 모듈의 `RabbitContainerConfig` 가 띄운다.

## 더 알아보기

- [docs/invalidation/outbox-invalidate.md](../docs/invalidation/outbox-invalidate.md): outbox 무효화의 보장 범위와 운용 제약
- [docs/concepts/dual-write.md](../docs/concepts/dual-write.md): DB 와 캐시에 따로 쓸 때 생기는 불일치
- [docs/invalidation/cdc-invalidate.md](../docs/invalidation/cdc-invalidate.md): DB 변경 로그로 무효화하는 방식
- [Microservices.io - Transactional outbox](https://microservices.io/patterns/data/transactional-outbox.html)
- [RabbitMQ - Consumer Acknowledgements and Publisher Confirms](https://www.rabbitmq.com/docs/confirms)
