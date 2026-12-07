package com.gmoon.versionedcache.cache;

import org.springframework.boot.autoconfigure.cache.CacheProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 묶음마다 캐시 버전을 Redis 에 둔다.
 * <p>
 * 모든 인스턴스가 같은 Redis 값을 읽으므로, 어느 인스턴스에서 올려도 모두 바로 새 버전을 본다.
 * 그래서 매번 Redis 에서 읽는다. 인스턴스 메모리에 캐시하면 다른 인스턴스가 올린 버전을 늦게 보게 된다.
 * <p>
 * 버전 키에는 TTL 을 두지 않는다. 버전 키가 사라지면 0 부터 다시 세어, 아직 살아 있는 옛 키를 다시 읽을 수 있다.
 * 버전 키도 {@code spring.cache.redis.key-prefix} 아래에 두므로 배포 버전이 바뀌면 함께 새로 시작한다.
 */
@Component
@RequiredArgsConstructor
public class CacheVersions {

	private final StringRedisTemplate redisTemplate;
	private final CacheProperties cacheProperties;

	/**
	 * 현재 버전. 한 번도 올린 적이 없으면 0 이다.
	 */
	public long current(VersionKey versionKey) {
		String version = redisTemplate.opsForValue().get(redisKeyOf(versionKey));
		return version == null ? 0L : Long.parseLong(version);
	}

	void increase(VersionKey versionKey) {
		redisTemplate.opsForValue().increment(redisKeyOf(versionKey));
	}

	private String redisKeyOf(VersionKey versionKey) {
		return cacheProperties.getRedis().getKeyPrefix() + "version:" + versionKey.value();
	}
}
