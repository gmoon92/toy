# Outbox Invalidate

> **무효화 지시를 DB에 같이 적어둔다.**

데이터 변경과 "이걸 지워라"는 지시를 **한 트랜잭션**에 넣는다.
그러면 변경만 남고 지시가 사라지는 일이 없다.
프로세스가 죽어도 지시는 테이블에 남아 있다가 나중에 실행된다.

---

DB 변경과 이벤트 저장을 같은 트랜잭션에 넣어, 무효화 이벤트 자체의 유실을 막는다.

## 동작

```mermaid
flowchart LR
    subgraph TX["DB Transaction"]
        U[UPDATE users] --> O[INSERT pending_eviction]
    end
    TX --> C[COMMIT]
    C --> P[Relay]
    P --> B[Broker]
    B --> I[Invalidator]
    I --> R[(Redis DEL)]
```

```sql
BEGIN;
UPDATE users SET email = ? WHERE id = ?;
INSERT INTO pending_eviction (policy, cache_key, recorded_at) VALUES ('USER', '1', NOW());
COMMIT;
```

PoC 의 `outbox-invalidate` 모듈은 이벤트가 아니라 **지울 캐시 키**를 적는다. 소비자는 키만 받아 지우면 되므로 이벤트를 해석할 필요가 없다.
릴레이는 테이블을 주기적으로 읽어 RabbitMQ 로 보내고, 브로커의 발행 확인을 받은 뒤 행을 지운다.

## 보장하는 것

| 항목 | 내용 |
|-----|-----|
| 이벤트 존재 | "DB는 변경됐는데 이벤트가 없는" 상황이 제거된다 |
| 재처리 가능 | 발행기가 죽어도 outbox 행이 남아 재기동 후 발행된다 |
| 순서 무관 | 지시가 삭제뿐이라 늦게 오거나 순서가 바뀌어도 옛 값을 되살리지 않는다. 캐시를 갱신하는 메시지였다면 키 단위 순서를 따로 지켜야 한다 |

## 보장하지 않는 것

| 항목 | 내용 |
|-----|-----|
| **exactly-once** | 발행 후 기록 전 종료 시 **중복 발행**. 컨슈머 멱등성 필수 |
| 즉시성 | 폴링·전파 지연만큼 stale window가 존재한다 |
| 발행 누락 | 개발자가 outbox 기록을 빠뜨리면 무효화가 사라진다. 벌크 UPDATE·직접 SQL 도 마찬가지다 |
| 늦게 도착한 옛 값 | 커밋 전에 옛 값을 읽은 조회가 DEL 보다 늦게 적재하면 stale 이 TTL 까지 남는다 → [write-invalidate.md](write-invalidate.md) |
| stale 크기 | TTL은 지속시간만 제한한다 → [consistency-levels.md](../concepts/consistency-levels.md) |

Outbox가 해결하는 것은 **dual-write 원자성**이지 중복 제거가 아니다.

### 운용 제약

폴링 릴레이(PoC 방식):

| 항목 | 내용 |
|-----|-----|
| 다중 릴레이 | 인스턴스마다 릴레이가 돌면 같은 행을 읽어 중복 발행한다. 막으려면 `SELECT ... FOR UPDATE SKIP LOCKED` 나 리더 선출이 필요하다 |
| 트랜잭션 유지 | 발행 확인을 기다리는 동안 DB 트랜잭션이 열려 있다 |
| 재시도 폭주 | 캐시 저장소가 오래 죽으면 소비자가 같은 메시지를 계속 다시 받는다. 재시도 간격과 dead-letter 큐가 필요하다 |

Debezium outbox 커넥터로 발행할 때:

| 항목 | 내용 |
|-----|-----|
| 큐로만 사용 | Debezium은 INSERT만 유효로 보고 UPDATE는 경고/오류, DELETE는 필터링한다 |
| 커넥터 범위 | outbox 테이블만 캡처해야 하며, 복수 outbox는 구조가 동일할 때만 가능 |
| 정리 부담 | 처리 완료 행의 cleanup이 별도 작업 (폴링 릴레이는 보낸 행을 바로 지운다) |

## 선택 기준

| 적합 | 부적합 |
|-----|-------|
| 무효화 유실을 허용하기 어려운 데이터(권한, 과금 정책) | 소규모 모놀리식 — 운영 복잡도가 이득보다 크다 |

## 검증

☑ 는 [outbox-invalidate 모듈](../../outbox-invalidate/README.md) 이 테스트로 고정했다.

```
☑ 커밋 직후 프로세스가 죽어도 재기동 후 무효화가 수행된다 (프로세스를 죽이는 대신 릴레이를 호출하지 않은 상태로 재현)
☑ 롤백 시 outbox 행이 남지 않는다
☑ 중복 발행 시에도 최종 캐시 상태가 같다 (멱등성)
☑ 브로커·캐시 저장소가 잠시 실패해도 다음 시도에서 무효화된다
□ 커밋부터 DEL까지 Invalidation Lag P99를 측정한다
```

Invalidation Lag 측정은 [poc-scenarios.md](../poc-scenarios.md) 의 측정 단계에서 한다.

## 관련

- [dual-write.md](../concepts/dual-write.md) · [cdc-invalidate.md](cdc-invalidate.md) · [event-driven-invalidate.md](event-driven-invalidate.md)
