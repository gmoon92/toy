# TTL Only

**DB가 바뀌어도 캐시를 지우지 않는** 전략이다.
키가 스스로 만료될 때까지 기다릴 뿐, 낡았다고 알려 주는 코드가 한 줄도 없다.

그래서 이 모듈이 증명하려는 명제는 하나다.
**DB 변경이 커밋될 때 이미 들어 있던 캐시 항목은, 그 항목에 남은 TTL 동안만 Redis 조회에서 적중한다.**
만료 직전에 항목을 읽은 요청은 만료 뒤에 응답할 수 있으므로, 사용자 응답 기준으로 반영 시한을 잡는다면 캐시를 읽고 응답하기까지의 시간도 더한다.
키가 만료된 뒤 캐시 미스가 나고 DB 조회에서 커밋된 변경이 보이면 새 값을 읽는다.
단, 변경 전 값을 읽은 요청이 커밋 **뒤에** 그 값을 캐시에 저장하면 그 저장 시점부터 TTL 이 새로 시작한다.

상한이 확정되면 "얼마나 틀릴 수 있는가"를 숫자로 답할 수 있다. 그 숫자를 받아들일 수 있는 조회라면 쓰기 경로에
캐시 삭제·재시도 같은 장치가 아예 필요 없다. 이것이 이 전략의 운영상 이점이다.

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
    participant C as Client
    participant Q as UserQueryService
    participant R as Redis
    participant D as MySQL

    C->>Q: findById(1)
    Q->>R: GET USER::1
    R-->>Q: MISS
    Q->>D: SELECT
    D-->>Q: User
    Q->>R: SET USER::1 (TTL 3s)
    Q-->>C: UserView

    Note over D: 다른 트랜잭션이 email 을 변경
    C->>Q: findById(1)
    Q->>R: GET USER::1
    R-->>Q: HIT (옛 값)
    Q-->>C: 변경 전 email

    Note over R: TTL 만료
    C->>Q: findById(1)
    Q->>R: GET USER::1
    R-->>Q: MISS
    Q->>D: SELECT
    Q-->>C: 변경된 email
```

DB 에서 이메일을 바꿔도 기존 캐시 키는 TTL 이 끝날 때까지 남는다. 키가 만료된 뒤 첫 조회는 DB 를 읽고, 커밋된 변경이 보이면 변경된 이메일을 돌려준다.
그 조회가 커밋 전 스냅샷을 읽으면 변경 전 이메일을 돌려주고 다시 캐시할 수 있다. 위 그림은 커밋된 변경이 보이는 경우다.

## 운영 가이드

### 언제 이 전략으로 충분한가

데이터 종류가 아니라 **조회 용도별로, DB 변경이 사용자에게 반영되기까지 허용할 수 있는 시간**을 먼저 정한다.
같은 재고라도 상품 목록 화면에서는 몇 분 늦어도 되지만 주문 확정에서는 안 된다.

| TTL 만으로 운영할 수 있다 | 즉시 반영하는 방식이 필요하다 |
|-----|-------|
| 화면 표시용 코드명·설명처럼 허용 지연 동안 이전 값이 보여도 업무에 문제가 없는 조회 | 주문 확정에 쓰는 재고·금액 |
| 변경이 드물고, 바뀌어도 다음 만료까지 기다릴 수 있는 설정 | 접근 권한 회수, 긴급 기능 차단처럼 바꾸면 곧바로 반영돼야 하는 값 |

### TTL 정하기

1. 조회 용도별 허용 반영 지연을 기준으로 후보 TTL 을 정한다. 변경 전 값을 읽은 요청이 커밋 뒤에 캐시를 채울 수 있다면, 커밋부터 그 적재까지 걸리는 시간에 TTL 을 더해 허용 지연 안에 드는지 본다. 그 적재 지연의 상한을 정할 수 없다면 TTL 만으로 반영 시한을 보장할 수 없다.
2. 후보 TTL 로 피크 시간대의 캐시 미스율, DB 조회량, 응답 지연을 확인한다. TTL 이 짧을수록 미스가 늘어 DB 부하가 커진다.
3. 허용 지연과 DB 가 감당할 부하를 함께 만족하는 값이 없다면 무효화 방식([write-invalidate](../write-invalidate/README.md) 등)을 검토한다. 무효화 뒤에도 변경 전 값을 읽은 요청이 캐시를 채울 수 있으므로, 그 적재를 막거나(예: [versioned-cache](../versioned-cache/README.md)) 그 경우까지 넣어 반영 시한을 검증한다.

### TTL 을 바꿔 배포할 때

Redis 의 TTL 은 키를 저장할 때 정해진다. TTL 을 바꿔 배포해도 **이미 있던 키는 옛 만료 시각 그대로** 남는다.
구버전과 신버전이 같은 캐시를 쓰는 동안에는 각 인스턴스가 자기 설정의 TTL 로 저장하므로, TTL 을 줄이는 배포라면 구버전의 마지막 적재분이 만료될 때까지 옛 TTL 이 남는다.
배포 직후 대표 키의 접두사와 남은 만료 시간(`PTTL`)을 확인하고, 배포 전부터 있던 키와 새로 적재한 키를 따로 본다.
배포 전후 캐시 미스율과 DB 조회량도 비교한다. `spring.cache.redis.time-to-live` 를 바꿔도 이 모듈의 캐시는 `CachePolicy` 의 TTL 을 쓰므로 바뀌지 않는다는 점도 놓치기 쉽다.

### Redis 장애 때

캐시 조회가 실패하면 `errorHandler` 가 예외를 처리하고 DB 조회를 진행한다. DB 조회 결과를 캐시에 저장하다 실패하면 이미 읽은 결과를 그대로 반환한다.
운영 전에 Redis 연결 실패와 타임아웃을 각각 재현해 실제로 DB 로 넘어가는지 확인한다(타임아웃이 길면 요청마다 그만큼 기다린 뒤 넘어간다).
장애 중에는 Redis 오류율, DB 조회량과 커넥션 풀 대기, API 응답 지연을 함께 본다. Redis 조회에 실패한 요청은 DB 로 간다. 캐시를 전혀 쓸 수 없으면 캐시 대상 조회가 모두 DB 로 향하고, 증가 폭은 평소 캐시 적중률과 장애 중 요청량에 따라 달라진다(적중률 90% 였다면 DB 조회가 약 10배).
복구 뒤에는 캐시 적중률과 DB 부하가 평소 수준으로 돌아오는지 확인한다.

### 만료가 한꺼번에 몰릴 때

배포 직후 일괄 적재처럼 여러 키를 같은 시각에 넣고 만료 직후 그 키들에 조회가 몰리면 DB 조회가 급증한다.
적재·재조회가 시간에 흩어져 있으면 같은 규모의 급증은 덜하다.
운영에서 TTL 에 무작위 편차(지터)를 준다면, 가장 긴 TTL 도 허용 반영 지연을 넘지 않게 범위를 정한다.
이 모듈은 만료 시점을 테스트에서 예측하려고 지터를 두지 않는다.

### 없는 데이터도 캐시한다

사용자가 없다는 조회 결과(`null`)도 같은 TTL 로 캐시한다. 같은 미등록 id 를 TTL 안에 반복 조회하면 DB 조회를 줄인다. 서로 다른 미등록 id 를 처음 조회할 때는 각각 DB 를 읽으므로, 무작위 id 로 두드리는 공격(Cache Penetration)까지 막지는 못한다.
대신 가입 전에 그 id 의 "없음" 이 캐시됐다면, 가입 뒤에도 키가 만료될 때까지 "없음" 이 반환될 수 있다.
가입 직후 조회가 필요한 서비스라면 "없음" 을 캐시할지, 캐시한다면 얼마나 유지할지 따로 정한다.
참고로 `RedisCache` 는 `null` 결과를 TTL 함수에 그대로 넘기므로, `NullValue` 를 보고 TTL 을 다르게 주는 분기는 동작하지 않는다(Redis 에 남은 TTL 로 확인).

## 구성

| 클래스 | 역할 |
|-------|-----|
| `CachePolicy` | 캐시 이름, TTL, 저장할 값의 타입을 정의한다 |
| `UserQueryService` | `@Cacheable` 로 사용자 조회 결과를 캐시한다 |
| `UserCommandService` | DB 의 사용자 정보를 바꾸며, 캐시 삭제나 갱신은 호출하지 않는다 |

## 설정

이 모듈에 필요한 것만 `config` 패키지에 직접 선언한다.
다른 모듈과 코드가 겹치는 것은 감수한다.

| 클래스 | 역할 |
|-------|-----|
| `CachePolicy` | 캐시 이름·TTL·값 타입 선언 |
| `CacheConfig` | 아래 빈 등록과 값 직렬화 |
| `ServiceCacheProperties` | `service.cache.*` 바인딩 |

값은 캐시마다 타입을 고정한 JSON(`Jackson2JsonRedisSerializer<T>`)으로 저장한다.
직렬화기 선택과 그 근거는 TTL 명제와 무관하므로 [cache-serializer-strategy](../../cache-serializer-strategy/README.md) 가 다룬다.

캐시별 TTL 은 `CachePolicy` 의 마지막 인수로 정하고, 생략하면 이 모듈의 기본값인 5분이다.
이 값은 캐시 항목을 저장할 때 적용하는 만료 시간이다. DB 변경 시점에 이미 저장돼 있던 항목에는 그 키의 남은 TTL 이 적용된다. 운영 값은 위 [TTL 정하기](#ttl-정하기) 를 따른다.

```java
USER(Name.USER, UserView.class, Duration.ofSeconds(3)),   // TTL 을 적으면 기본값(5분)을 덮어쓴다
PROFILE(Name.PROFILE, ProfileView.class);                  // 생략하면 5분
```

이름이 겹치는 정책은 따로 검사하지 않는다. 캐시 설정을 만들 때 `Collectors.toMap` 이 같은 이름에서 기동을 막는다.
키 직렬화기도 지정하지 않는다. Spring Data Redis 기본값이 이미 문자열이다.

등록하는 빈은 둘이다.

| 빈 | 이유 |
|---|---|
| `cacheManagerCustomizer` | 정책별 TTL·직렬화, `SCAN` 으로 비우기, 정책 없는 캐시명 조회 차단, `spring.cache.cache-names` 금지 |
| `errorHandler` | 캐시 조회 실패 시 DB 조회를 진행하고, 적재 실패 시 이미 읽은 결과를 반환하도록 예외를 처리한다 ([Redis 장애 때](#redis-장애-때)) |

무효화 파이프라인과 기동 검증기는 등록하지 않는다. 앞의 것은 지우는 일이 없어 쓸 데가 없고,
검증기는 설정 실수를 막는 보조 장치라 TTL 명제와 무관하다.

캐시 이름은 `CachePolicy` 에서만 나온다. `spring.cache.cache-names` 는 값이 무엇이든 기동을 막는다.
Boot 는 그 속성의 캐시를 커스터마이저보다 먼저 기본 설정(JDK 직렬화, 만료 없음)으로 만들어 두므로,
두 곳에서 이름을 받으면 어느 쪽이 빠졌는지 따지는 검사가 따로 필요해진다. 한 곳으로 모으면 그 검사가 필요 없다.

Boot 표준으로 표현할 수 있는 값은 `spring.cache.redis.*` 에, 그렇지 않은 값만 `service.cache` 아래에 둔다.

```yaml
spring:
  cache:
    redis:
      key-prefix: "cache-ttl-only:"
      # time-to-live: 5m        # 스프링 표준 기본 TTL. 지금은 CachePolicy 가 TTL 을 정하므로 쓰지 않는다
      enable-statistics: true

service:
  cache:
    clear:
      scan-batch-size: 1000
```

## TTL 을 3초로 둔 이유

운영 값이 아니라 **관측을 위한 값**이다.
테스트는 캐시 만료를 기다린 뒤 변경된 값이 반환되는지 확인한다. 기다리는 시간을 줄이려고 TTL 을 3초로 뒀다.
지터를 두지 않은 것은 만료 시점을 예측하기 위해서다.

## 검증

```bash
./gradlew :spring-cache:cache-invalidation-strategy:ttl-only:test
./gradlew :spring-cache:cache-invalidation-strategy:ttl-only:test -Ptestcontainers
```

기본 경로는 로컬 공유 DB(`_settings/docker/docker-compose.yml`)를 쓰고,
`-Ptestcontainers` 는 컨테이너를 띄워 접속 정보만 덮어쓴다.
스키마명·`ddl-auto`·샘플 데이터는 두 경로가 동일하다.

TTL 명제를 고정한 테스트(`UserQueryServiceTest`):

| 테스트가 고정한 동작 |
|-------------------|
| 첫 조회만 DB를 읽고 이후는 캐시가 응답한다 |
| TTL 만료 전에는 변경 전 값을 반환한다 |
| TTL이 만료되면 변경된 값을 반환한다 |
| 키를 먼저 캐시에 넣고 DB 값을 바꾼 뒤, 옛 값이 마지막으로 보인 시점이 그 키의 TTL 을 넘지 않는다 |
| not-found도 캐시되어 존재하지 않는 키가 DB를 반복해서 때리지 않는다 |

명제와 별개로 설정 실수를 막는 안전장치(`CacheConfigTest` 등):

| 테스트가 고정한 동작 |
|-------------------|
| 모든 정책이 양수 TTL 을 가진다 |
| 기동한 뒤 모든 정책 캐시가 만료를 가진다 |
| `spring.cache.cache-names` 를 적으면 기동을 막는다 |
| 정책 TTL 이 Redis 기본 TTL 을 덮어쓰고, 키 접두사·null 캐싱 설정은 물려받는다 |
| 캐시를 비울 때 `KEYS` 대신 `SCAN` 을 쓴다 |

## 관련 문서

- [docs/invalidation/ttl-only.md](../docs/invalidation/ttl-only.md)
- [docs/concepts/ttl.md](../docs/concepts/ttl.md)
- [docs/concepts/stampede.md](../docs/concepts/stampede.md)
