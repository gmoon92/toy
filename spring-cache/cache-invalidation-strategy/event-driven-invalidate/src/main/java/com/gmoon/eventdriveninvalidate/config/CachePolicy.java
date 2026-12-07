package com.gmoon.eventdriveninvalidate.config;

import java.time.Duration;

/**
 * 이 모듈이 쓰는 로컬 캐시를 전부 여기에 선언한다.
 * <p>
 * 로컬 TTL 은 무효화 방송이 빠졌을 때 옛 값이 보이는 시간의 상한이다.
 * pub/sub 은 메시지를 보관하지 않으므로, 발행이 실패하거나 구독이 끊긴 동안 바뀐 값은 이 시간만큼 남을 수 있다.
 * 그래서 Redis 를 공용 캐시로 둘 때의 TTL 보다 짧게 잡는다.
 * <p>
 * 최대 개수는 서버마다 같은 값이 한 벌씩 생긴다는 점을 감안해 서버 힙 기준으로 정한다.
 */
public enum CachePolicy {

	USER(Name.USER, Duration.ofSeconds(3), 10_000);

	private final String cacheName;
	private final Duration ttl;
	private final long maximumSize;

	CachePolicy(String cacheName, Duration ttl, long maximumSize) {
		this.cacheName = cacheName;
		this.ttl = ttl;
		this.maximumSize = maximumSize;
	}

	public String cacheName() {
		return cacheName;
	}

	public Duration ttl() {
		return ttl;
	}

	public long maximumSize() {
		return maximumSize;
	}

	/**
	 * 애노테이션 속성은 컴파일 상수만 받으므로 캐시 이름을 상수로 따로 둔다.
	 */
	public static final class Name {
		public static final String USER = "USER";

		private Name() {
		}
	}
}
