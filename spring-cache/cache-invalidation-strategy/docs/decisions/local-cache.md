# 로컬 캐시: Caffeine 과 직접 만든 Redis pub/sub 무효화

| 항목 | 내용 |
|---|---|
| 상태 | 채택 (2026-12-07) |
| 적용 범위 | [event-driven-invalidate](../../event-driven-invalidate/README.md) 모듈과, 이후 로컬 캐시(L1)를 두는 모든 모듈 |
| 전제 | Spring Boot 3.5, Spring `@Cacheable`, Spring Data Redis 기본 클라이언트(Lettuce), 공용 Redis |

## 맥락

Redis 하나를 공용 캐시로 쓰면 무효화는 `DEL` 한 번으로 끝난다. 모든 서버가 같은 키를 보기 때문이다.

조회가 많아 Redis 왕복까지 줄이려고 서버 메모리에 로컬 캐시를 두면 사정이 달라진다.
서버마다 사본이 생기므로, 한 서버에서 지운 것이 다른 서버의 사본에는 닿지 않는다.
그래서 "이 키가 바뀌었다" 를 모든 서버에 알리는 통로가 필요하다.

```mermaid
flowchart LR
    W[서버 A: 쓰기 커밋] -->|DEL| R[(Redis 공용 캐시)]
    W -->|무효화 방송| C{{pub/sub 채널}}
    C --> A[서버 A 로컬 캐시 삭제]
    C --> B[서버 B 로컬 캐시 삭제]
    C -.->|구독이 끊긴 동안은 받지 못함| D[서버 C 로컬 캐시: 옛 값 유지]
```

결정할 것은 둘이다. 값을 담을 **엔진**과, 다른 서버에 삭제를 알릴 **무효화 통로**다.

## 결정

1. 엔진은 **Caffeine** 을 쓴다.
2. 무효화 통로는 **Redis pub/sub 을 직접 구현**한다. 커밋 후 리스너가 무효화 메시지를 발행하고, 서버마다 구독해 자기 로컬 캐시를 지운다.
3. pub/sub 은 메시지를 보관하지 않으므로 유실에 대비한다.
   - 로컬 캐시 TTL 을 Redis TTL 보다 짧게 둔다. 유실됐을 때 옛 값이 보이는 시간의 상한이 된다.
   - 구독이 끊겼다가 다시 연결되면 그 서버의 로컬 캐시를 전부 비운다. 끊긴 동안 놓친 메시지가 무엇인지 알 수 없기 때문이다.
4. 채널 이름에 애플리케이션(테스트에서는 모듈) 접두사를 붙인다. pub/sub 채널은 Redis DB 번호와 관계없이 서버 전체가 공유하므로, 같은 Redis 를 쓰는 다른 애플리케이션이나 병렬 빌드의 메시지가 섞인다.

## 검토한 대안

### 엔진

| 후보 | 판단 | 근거 |
|---|---|---|
| **Caffeine** | 채택 | 활발히 유지된다(3.3.1, 2026-10). Spring Boot 가 `CaffeineCacheManager` 를 자동 구성한다. 축출 정책(W-TinyLFU)과 비동기 적재를 지원한다 |
| Ehcache 3 | 보류 | 유지되고 있다(3.11.1, 2025-08). 디스크·힙 밖 저장, JCache 표준, Hibernate 2차 캐시가 필요할 때 고른다. 메모리 캐시만 필요하면 설정과 의존성이 무겁다 |
| cache2k | 제외 | Spring Boot 가 지원하지만 2.6.1(2022-02) 뒤로 릴리스가 없다 |
| Guava Cache | 제외 | Caffeine 이 사실상 후속이다 |

### 무효화 통로

| 후보 | 판단 | 근거 |
|---|---|---|
| **직접 만든 Redis pub/sub** | 채택 | 추가 인프라가 없다. `@Cacheable` 을 그대로 쓴다. 유실 경로가 코드에 드러나 테스트로 고정할 수 있다 |
| Redis 서버 지원 클라이언트 캐싱 (`CLIENT TRACKING`, Redis 6+) | 제외 | 클라이언트가 읽은 키를 Redis 가 기억했다가 바뀌면 직접 무효화를 보낸다. 앱이 발행할 필요가 없어 가장 깔끔하다. 그러나 Spring 기본 클라이언트인 Lettuce 의 구현(`ClientSideCaching`)은 7.8 에서 deprecated 됐고 대체 API 는 아직 없다. standalone 구성만 지원한다. Jedis 는 5.2 부터 지원하지만 Redis 7.4+ 와 RESP3 가 필요하고, Spring Data Redis 의 `JedisConnectionFactory` 로 쓸 수 있는지는 확인하지 못했다 |
| Redisson `RLocalCachedMap` (니어 캐시) | 제외 | 무효화 방송과 재연결 전략(끊겼으면 로컬을 비우는 CLEAR, 무효화 로그를 10분 보관했다가 재연결 때 해당 키만 지우는 LOAD)이 내장돼 있다. 그러나 `@Cacheable` 에 붙이는 로컬 캐시 매니저(`RedissonSpringLocalCachedCacheManager` 등)는 Redisson PRO(유료) 전용이다. 오픈소스판은 `RLocalCachedMap` 을 코드에서 직접 다뤄야 한다 |
| Hazelcast·Infinispan 니어 캐시 | 제외 | 데이터 그리드 클러스터를 하나 더 운영해야 한다. Redis 를 공용 캐시로 쓰는 구조에는 맞지 않는다 |
| 메시지 브로커(RabbitMQ·Kafka) 방송 | 보류 | 메시지 보관과 재전달로 유실을 줄일 수 있다. 다만 로컬 캐시 무효화는 서버마다 받아야 하므로 서버별 큐(또는 소비자 그룹)를 관리해야 한다. pub/sub 의 유실이 TTL 상한으로 감당되지 않을 때 다시 본다 |

## 결과

얻는 것

- 조회가 로컬 메모리에서 끝나 Redis 왕복이 줄어든다.
- 추가 인프라 없이 여러 서버의 로컬 캐시를 함께 무효화한다.
- 무효화가 빠지는 경로(구독 끊김)와 그 상한(로컬 TTL)이 코드와 테스트에 드러난다.

치르는 것

- 무효화는 최대 한 번 전달이다. 구독이 끊긴 동안 바뀐 값은 재연결로 로컬 캐시를 비우거나 로컬 TTL 이 지날 때까지 옛 값으로 보인다.
- 발행·구독·재연결 처리 코드를 직접 유지한다.
- 쓰기 경로가 발행을 빠뜨리면 로컬 캐시도 지워지지 않는다. 엔티티 이벤트와 `publishEvent` 를 함께 받는 커밋 후 리스너 구조([write-invalidate](../../write-invalidate/README.md))에 발행을 얹어 누락을 줄인다.
- 서버 수만큼 같은 값이 메모리에 중복된다. 로컬 캐시 크기 상한(`maximumSize`)을 서버 힙 기준으로 정한다.

## 다시 검토할 조건

| 조건 | 다시 볼 대안 |
|---|---|
| Lettuce 가 새 클라이언트 캐싱 API 를 내놓는다 | `CLIENT TRACKING` 기반 무효화. 앱의 발행 코드를 없앨 수 있다 |
| Redisson PRO 를 도입한다 | Redisson 니어 캐시. 재연결 전략을 직접 만들 필요가 없다 |
| 로컬 TTL 상한으로도 옛 값 노출을 감당할 수 없다 | 메시지 브로커 방송, 또는 로컬 캐시를 두지 않는다 |
| 로컬 캐시에 디스크·힙 밖 저장이 필요하다 | Ehcache 3 |

## 확인한 출처 (2026-12 기준)

- [Spring Boot Caching reference](https://docs.spring.io/spring-boot/reference/io/caching.html)
- [Caffeine 버전 기록 (Snyk)](https://security.snyk.io/package/maven/com.github.ben-manes.caffeine%3Acaffeine)
- [cache2k releases](https://github.com/cache2k/cache2k/releases)
- [Lettuce New & Noteworthy](https://redis.github.io/lettuce/new-features/)
- [Lettuce 6.0.0 release notes](https://github.com/redis/lettuce/releases/tag/6.0.0.RELEASE)
- [Redis: client library support for client-side caching](https://redis.io/blog/faster-redis-client-library-support-for-client-side-caching/)
- [Jedis releases](https://github.com/redis/jedis/releases)
- [Redisson Cache API implementations](https://redisson.pro/docs/cache-api-implementations/)
- [Redisson Collections reference](https://redisson.pro/docs/data-and-services/collections/)
