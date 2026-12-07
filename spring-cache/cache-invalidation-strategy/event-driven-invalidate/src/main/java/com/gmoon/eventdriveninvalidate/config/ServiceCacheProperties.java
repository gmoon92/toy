package com.gmoon.eventdriveninvalidate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;

/**
 * 이 모듈이 쓰는 캐시 설정만 바인딩한다. TTL 과 최대 개수는 {@link CachePolicy} 가 정한다.
 * <p>
 * 모든 값은 필수다. 기본값을 두지 않는다. 빠지면 기동을 막는다.
 *
 * <pre>
 * service:
 *   cache:
 *     invalidation:
 *       channel: "my-app:cache-invalidation"
 * </pre>
 */
@ConfigurationProperties(prefix = "service.cache")
public record ServiceCacheProperties(Invalidation invalidation) {

	public ServiceCacheProperties {
		Assert.notNull(invalidation, "service.cache.invalidation must be declared");
	}

	/**
	 * 무효화를 방송할 Redis pub/sub 채널.
	 * <p>
	 * 채널은 Redis DB 번호와 관계없이 서버 전체가 공유한다. 같은 Redis 를 쓰는 다른 애플리케이션의 메시지가
	 * 섞이지 않도록 애플리케이션 이름을 접두사로 붙인다.
	 */
	public record Invalidation(String channel) {

		public Invalidation {
			Assert.hasText(channel, "service.cache.invalidation.channel must be declared");
		}
	}
}
