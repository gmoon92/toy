# Write Update

DB 가 바뀌면 캐시를 **지우지 않고 새 값으로 덮어쓰는** 전략이다(`@CachePut`).
쓰기에서 새 값을 캐시에 저장해 두면, 이후 같은 키의 조회가 캐시에 적중해 DB 조회를 줄인다는 이점이 있다.
같은 저장소의 다른 모듈은 모두 삭제를 쓰고, 이 모듈은 갱신이 어떤 조건에서 어긋나는지 보여 주는 대조군이다.

이 모듈이 증명하려는 명제는 둘이다.

- 캐시를 먼저 갱신한 뒤 DB 트랜잭션이 롤백되면 DB 와 캐시가 어긋난다.
- 롤백이 없어도, 같은 키를 바꾸는 두 쓰기의 DB 커밋 순서와 Redis 갱신 순서가 뒤집히면 어긋난다.

어긋난 캐시 항목은 다시 갱신하거나 지우지 않으면 만료될 때까지 남는다.

## Environment

- Java 21
- Spring Boot 3.5.0
- Hibernate 6.6.15.Final
- MySQL 8.4.4
- Redis 7
- Testcontainers 1.21.3

## 동작

```mermaid
sequenceDiagram
    participant W as Writer
    participant D as MySQL
    participant R as Redis
    participant O as 다른 트랜잭션

    W->>D: UPDATE (미커밋)
    W->>R: SET USER::1 (새 값)
    O->>R: GET USER::1
    R-->>O: 새 값 (DB 에서는 아직 안 보임)
    W->>D: ROLLBACK
    Note over D,R: DB=옛 값, Cache=새 값 — TTL 까지 지속
```

위 그림에서 호출자는 트랜잭션을 시작한 뒤 `changeEmail` 을 부른다. `changeEmail` 이 반환되면 `@CachePut` 이 반환값을 Redis 에 저장하지만, 호출자의 트랜잭션은 아직 열려 있다.
그사이 다른 요청이 캐시를 읽으면 커밋 전 값을 본다. 호출자가 이후 롤백하면 DB 는 옛 값으로 돌아가고 Redis 에는 새 값이 남는다.

## 운영 가이드

### 언제 쓰나

쓰기 직후 같은 키를 자주 조회하고, 쓰기 경로에서 캐시 값을 쉽게 만들 수 있다면 갱신을 고려할 만하다.
삭제 방식에서 변경 직후 첫 조회가 DB 까지 가는 빈도와 비용을 보고, 미리 값을 채워 두는 이점이 있는지 판단한다.
캐시 값이 여러 테이블의 조합이라 쓰기마다 다시 만들기 어렵다면 이점이 줄어든다.

적용 전에는 커밋 전에 캐시가 갱신될 수 있는지, 같은 키의 쓰기가 겹칠 때 DB 커밋 순서와 Redis 갱신 순서가 뒤집힐 수 있는지 확인한다.
잘못된 값 노출을 허용할 수 없다면 **커밋 후 무효화**를 후보로 둔다. 무효화도 커밋 전에 하거나, 삭제 뒤 동시 조회가 옛 값을 다시 넣는 경로가 있으면 옛 값이 남으므로 그 경로까지 확인한다([write-invalidate](../write-invalidate/README.md)).

| 조건 | 확인할 것 |
|-----|---------|
| 호출자가 시작한 트랜잭션 안에서 갱신하고, 그 트랜잭션이 나중에 롤백될 수 있다 | 쓰기 메서드를 감싸는 파사드·배치가 있는지, 그 트랜잭션이 롤백되는 경로가 있는지 |
| 같은 키를 바꾸는 쓰기가 겹칠 수 있다 | API 뿐 아니라 배치·관리자 기능까지 같은 키를 바꾸는 경로를 모두 찾는다 |

### TTL 정하기

어긋난 값이 얼마나 오래 노출돼도 되는지, 만료 뒤 조회가 DB 로 돌아갈 때의 부하를 얼마나 감당할 수 있는지를 함께 보고 정한다.
TTL 은 어긋남을 막는 장치가 아니다. 잘못된 값이 다시 저장되지 않는다면, 한 번 저장된 값이 만료되기까지 읽힐 수 있는 시간을 제한할 뿐이다(다시 저장되면 그때부터 새로 센다).
TTL 설정을 줄여도 기존 키는 저장 때의 TTL 을 그대로 가지므로 `PTTL` 로 확인하고, 기존 키의 노출을 바로 끊어야 하면 그 키를 지운다.

### 배포 전후에 확인할 것

| 시점 | 확인 |
|-----|-----|
| 배포 전 | 같은 키에 쓰기 두 건이 겹칠 때, DB 변경이 롤백될 때 각각 어떤 값이 조회되는지. Redis 갱신이 실패할 때 요청 결과와 캐시에 남는 값 |
| 배포 후 | 이득은 캐시 적중률과 변경 직후 조회의 DB 호출 감소로 본다. 문제는 Redis 갱신 실패율과 DB·캐시 값 불일치 표본(일부 키를 골라 DB 값과 비교)으로 찾는다 |
| 장애 때 | 영향받은 키의 Redis 값과 남은 TTL(`PTTL`)을 기록한다. 그 키의 쓰기와 캐시 적재를 잠시 막고, 늦게 도착하는 적재와 이전 스냅샷을 읽는 진행 중 조회가 끝난 뒤 **새 DB 트랜잭션**에서 커밋된 값을 읽어 비교한다. 다르면 키를 지우고, 적재를 재개한 뒤 새 조회 결과와 다시 채워진 캐시 값이 DB 와 맞는지 확인한다 |

## 구성

| 클래스 | 역할 |
|-------|-----|
| `user/UserCommandService` | `changeEmail` 에 `@CachePut`. 반환값이 조회 모델 `UserView` 다 |
| `user/UserQueryService` | `@Cacheable` 만 선언한다 |
| `config/*` | Redis 캐시 설정과 TTL 을 선언한다. [ttl-only](../ttl-only/README.md#설정) 와 같은 설정을 복사했다 ([TTL 정하기](#ttl-정하기)) |

`changeEmail` 은 이메일을 바꾼 뒤 조회 응답에 쓰는 `UserView` 를 만들어 반환한다. `@CachePut` 이 이 반환값을 저장하므로,
`UserView` 에 여러 테이블의 필드가 들어간다면 쓰기 메서드도 그 필드까지 채워야 한다 → [갱신과 무효화의 차이](../docs/concepts/why-invalidate-not-update.md)

등록과 삭제에는 캐시를 걸지 않는다. 이 모듈의 관심은 갱신이다.

### 삭제는 갱신으로 처리할 수 없다

지운 데이터에는 덮어쓸 새 값이 없다. 그래서 갱신 방식을 쓰더라도 삭제는 **무효화**로 처리한다.
Spring 에서는 `@CacheEvict` 다. 캐시 제품이 DB 쓰기까지 대신하는 Write-Through(Coherence 의 `CacheStore` 등)도 삭제는 따로 지운다.

| 형태 | 수정 | 삭제 |
|-----|-----|-----|
| 애플리케이션 갱신 (Spring) | `@CachePut` | `@CacheEvict` |
| 캐시 제품의 Write-Through (Coherence 등) | `put` → `CacheStore.store` | `remove` → `CacheStore.erase` |

이 PoC 는 수정 경로만 테스트한다. 이미 캐시에 있는 사용자를 DB 에서 지울 때 그 키를 비우지 않으면, 만료될 때까지 지운 사용자가 조회된다.
삭제 경로에 `@CacheEvict` 를 걸 때는 비우는 시점도 확인한다. 커밋 전에 비우면 그사이 다른 요청이 삭제 전 값을 읽어 다시 넣을 수 있고,
삭제가 커밋된 뒤에도 그 값이 남는다([write-invalidate](../write-invalidate/README.md)).

## 테스트가 고정한 동작

| 상황 | 결과 |
|-----|-----|
| 쓰기가 트랜잭션을 직접 소유 | 변경 직후 조회가 새 값을 반환하고 **DB 를 읽지 않는다** (삭제 방식 대비 MISS 1회 절약) |
| 바깥 트랜잭션 참여, 커밋 전 | 다른 트랜잭션이 DB 에서는 안 보이는 미커밋 값을 **캐시로 읽는다** |
| 바깥 트랜잭션 롤백 | DB 는 옛 값, 캐시는 새 값. 이후 조회도 일어나지 않은 변경을 돌려준다 |
| 같은 키의 두 쓰기가 겹치고, Redis 적재 순서가 DB 커밋 순서와 반대 | DB 는 마지막에 커밋한 값, 캐시는 마지막에 적재한 값. 둘 다 커밋됐는데도 어긋난다 |

표는 테스트 결과를 상황별로 묶은 것이다. `@CachePut` 을 `@CacheEvict` 로 바꾸면 변경 직후 새 값을 반환하는지 보는 테스트는 그대로 통과하고(첫 조회가 DB 를 읽을 뿐이다), 나머지 다섯 테스트는 실패한다.
테스트가 덮어쓰기와 삭제를 구분한다는 확인이다. 같은 키를 비우는 두 연산끼리는 순서가 바뀌어도 결과가 같으므로, 위 동시 쓰기의 순서 역전이 생기지 않는다.

### 동시 쓰기의 순서 역전

```mermaid
sequenceDiagram
    participant B as 쓰기 B
    participant A as 쓰기 A
    participant R as Redis
    participant D as MySQL

    B->>R: SET (B 의 값)
    A->>D: UPDATE · COMMIT
    A->>R: SET (A 의 값)
    B->>D: UPDATE · COMMIT
    Note over R,D: DB=B, Cache=A — TTL 까지 지속
```

두 쓰기의 Redis 갱신 순서와 DB 커밋 순서를 맞춰 주는 장치가 없으므로, 롤백이 없다는 조건만으로는 어긋남을 막지 못한다.
그림의 순서가 성립하려면 B 가 Redis 에 값을 저장할 때 같은 DB 행의 UPDATE 가 아직 실행되지 않아야 한다(이미 UPDATE 했다면 행 잠금 때문에 A 가 기다린다).
이 테스트에서는 JPA 가 엔티티 변경을 커밋할 때 UPDATE 로 보내므로(flush), `changeEmail` 이 반환된 시점에는 아직 잠금이 없다. JPA 는 쿼리 실행이나 명시적 `flush()` 로 커밋 전에도 UPDATE 를 보낼 수 있고, 잠금 조회로 먼저 잠금을 잡을 수도 있다. 그런 경로라면 그림의 순서가 그대로 생기지 않는다.
테스트는 B 가 Redis 에 값을 쓴 직후 B 를 멈춘다. 그사이 A 가 DB 커밋과 Redis 갱신을 마치고, 마지막으로 B 가 UPDATE 와 커밋을 진행한다.
그러면 DB 에는 마지막에 커밋한 B 의 값이, Redis 에는 마지막에 저장한 A 의 값이 남는다. 같은 키의 쓰기가 겹치지 않거나 두 순서가 같으면 역전은 일어나지 않는다.

테스트는 Spring 이 캐시 처리와 트랜잭션 처리를 어떤 순서로 적용하는지에 기대지 않는다. 테스트가 먼저 트랜잭션을 열고 그 안에서 쓰기 메서드를 부른다.
메서드가 반환한 뒤에도 테스트가 커밋할 때까지 트랜잭션이 열려 있으므로, 캐시 갱신과 커밋 사이에 다른 쓰기를 끼워 넣을 수 있다.

## 실행

```bash
./gradlew :spring-cache:cache-invalidation-strategy:write-update:test
./gradlew :spring-cache:cache-invalidation-strategy:write-update:test -Ptestcontainers
```

## 관련 문서

- [docs/write/write-through.md](../docs/write/write-through.md)
- [docs/concepts/why-invalidate-not-update.md](../docs/concepts/why-invalidate-not-update.md)
