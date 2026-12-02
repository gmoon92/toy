# 캐시 값 역직렬화 공격

캐시 값이 **복원할 클래스를 스스로 지목하는** 직렬화기는, Redis 에 값을 쓸 수 있는 사람이 애플리케이션 안에서 어떤 객체를 만들지 고르게 한다.
이 문서는 그 공격 면이 직렬화기마다 어떻게 다른지, 이 모듈의 테스트가 무엇을 고정했는지, 조사로만 확인하고 테스트로 남기지 않은 것이 무엇인지 정리한다.

## 전제 — 누가 캐시 값을 쓸 수 있는가

공격자는 Redis 에 임의의 바이트를 쓸 수 있어야 한다. 다음 경우에 그렇다.

- 인증 없이 열린 Redis, 또는 여러 서비스가 함께 쓰는 Redis 에서 다른 서비스가 뚫린 경우
- SSRF 로 내부 Redis 에 명령을 보낼 수 있는 경우
- 캐시 키에 사용자 입력이 섞여 다른 키의 값을 덮어쓸 수 있는 경우

이 전제가 성립하면, 값을 읽는 애플리케이션이 공격자가 고른 클래스를 만드는지가 곧 피해의 크기다.

```mermaid
flowchart LR
    A[공격자] -->|임의 바이트 SET| R[(Redis)]
    R -->|GET| S[직렬화기]
    S -->|값이 지목한 클래스 생성| G[가젯 체인 입구]
```

## 직렬화기별 공격 면

| 직렬화기 | 복원 타입을 누가 정하나 | 공격 면 | 모듈 |
|---|---|---|---|
| 타입 고정 JSON (`Jackson2JsonRedisSerializer<T>`) | 읽는 코드가 선언한 타입 | **없음** — 값에 클래스 이름이 없다 | `typed-json` |
| 타입 지명 JSON (`GenericJackson2JsonRedisSerializer`) | 값의 `@class` | 허용 목록으로 좁힌다. 목록이 없으면 클래스패스 전체 | `polymorphic-json` |
| JDK 직렬화 (`JdkSerializationRedisSerializer`, Boot 기본값) | 값의 클래스 기술자 | 클래스패스의 `Serializable` 전체. 읽는 것만으로 `readObject` 훅이 실행된다 | `filtered-jdk` |

새로 짠다면 타입 고정 JSON 을 쓴다. 공격 면을 줄이는 게 아니라 아예 없앤다.

## 모듈 테스트가 고정한 것

| 명제 | 테스트 |
|---|---|
| 타입 고정 JSON 은 값에 타입 정보 없이 데이터만 남긴다 | `TypedJsonTest` · 값을 쓰면 |
| 타입 지명 JSON 은 복원할 클래스 이름을 값 안에 남긴다 | `PolymorphicJsonTest` · 값을 쓰면 |
| 허용 목록 밖 클래스를 지목한 값은 **생성자가 돌기 전에** 거부한다 | `PolymorphicJsonTest` · 값이 허용 목록 밖의 클래스를 지목하면 (`Intruder`) |
| JDK 직렬화는 필터가 없으면 읽는 것만으로 `readObject` 가 실행된다 | `FilteredJdkTest` · 허용 목록 밖의 클래스가 실린 값을 읽으면 (`Gadget`) |
| 필터를 걸면 `readObject` 가 돌기 전에 거부한다 | 같은 테스트 |
| 허용 목록 없이는 JDK 직렬화기를 만들 수 없다 | `FilteredJdkTest` · 허용 목록에 패턴을 적지 않으면 |

`PolymorphicJson.allowing` 도 빈 허용 목록을 거부하지만, 코드의 인자 검사일 뿐 테스트는 없다.

## 조사로 확인했지만 테스트로 남기지 않은 것

2026-10 에 spring-data-redis 3.5.0 · jackson-databind 2.19.0 의 소스와 바이트코드를 직접 읽고 실행해 확인했다.

### 1. 타입 지명 JSON 은 조용히 틀리기 쉽다

올바른 구성에는 서로 독립적인 설정이 모두 필요하다. 하나라도 빠지면 **예외 없이** 다른 동작으로 되돌아간다.

| 빠뜨린 것 | 결과 |
|---|---|
| 빌더 대신 `new GenericJackson2JsonRedisSerializer(mapper)` | 기본 타이핑이 켜지지 않아 `@class` 가 안 실린다. 읽으면 `LinkedHashMap` 이 돌아와 호출부에서 `ClassCastException` |
| 빌더에 `ObjectMapper` 를 넘기고 `defaultTyping(true)` 를 빠뜨림 | 위와 같다 (`PolymorphicJson` javadoc) |
| `ObjectMapper` 에 허용 목록을 걸지 않음 | Jackson 기본 검증기 `LaissezFaireSubTypeValidator` 는 모든 클래스를 허용한다 |
| 허용 목록에 `allowIfBaseType(Object.class)` 를 섞음 | 허용 목록이 **통째로 무력화**된다. 아래 2번 |

이 저장소의 옛 코어 모듈도 첫 번째 실수를 했고, `.contains("kim")` 만 확인하던 테스트가 그것을 통과시켰다.
`@class` 가 실렸는지는 값 문자열에 클래스 이름이 있는지로 확인해야 한다(`PolymorphicJsonTest` 가 그렇게 한다).

### 2. `allowIfBaseType(Object.class)` 는 허용 목록을 버린다

`validateBaseType` 이 `ALLOWED` 를 돌려주면 `StdTypeResolverBuilder.verifyBaseTypeValidity` 가 `Id.CLASS` 조합에서 `LaissezFaireSubTypeValidator.instance` 를 대신 쓴다.
실측에서 `allowIfBaseType(Object.class)` + `allowIfSubType(...)` 조합은 `javax.naming.InitialContext`·`HashMap` 을 통과시켰고,
`allowIfSubType(...)` 만 건 조합은 모두 막았다. `PolymorphicJson` 이 `allowIfSubType` 만 쓰는 이유다.

### 3. 거부되어도 static initializer 는 실행된다

허용 목록 밖 클래스는 인스턴스가 만들어지지 않았지만, 그 클래스의 static initializer 는 거부되기 전에 실행됐다.
`PolymorphicJsonTest` 는 생성자가 돌지 않는 것까지만 확인한다. static initializer 에서 실제 피해로 이어지는 가젯이 지금 클래스패스에 있는지는 조사하지 않았다.

### 4. 컬렉션은 JDK 내부 클래스 이름까지 값에 싣는다

`List.of(...)` 를 담으면 `java.util.ImmutableCollections$List12` 가 `@class` 로 실리고, 원소 수에 따라 `$ListN` 으로 바뀐다.
그래서 허용 목록에 `java.util.` 을 넣어야 하고(`PolymorphicJson.allowing` 의 인자 설명), JDK 버전이 바뀌면 그 이름도 바뀔 수 있다.

## 타입 지명 JSON 을 꼭 써야 한다면

1. 빌더 + `defaultTyping(true)` + 허용 목록을 건 `ObjectMapper`
2. 허용 목록은 `allowIfSubType` 으로만 만든다. `allowIfBaseType` 을 쓰지 않는다
3. 허용 목록 없이 만들 수 없게 한다
4. 허용 목록 밖 클래스를 지목한 값이 거부되는지 적대적 테스트로 고정한다

`PolymorphicJson` 이 이 네 가지를 구현한 예다.

## 미검증

| 주장 | 상태 |
|---|---|
| `@class` 로 값이 +83% 커진다 (295B → 541B) | 다른 조사의 수치. "더 크다"는 `PolymorphicJsonTest` 가 고정했지만 비율은 재측정하지 않았다 |
| static initializer 로 실제 피해가 닿는 가젯이 현 클래스패스에 있는가 | 조사하지 않았다. 위 3번은 이론적 면이다 |

## 관련

- [README](../README.md) — 직렬화기 선택 결론과 모듈별 명제
- [cache-invalidation-strategy/docs/concepts/serialization.md](../../cache-invalidation-strategy/docs/concepts/serialization.md) — 포맷 비교·압축·스키마 진화와 `activateDefaultTyping` 설정 통념
