package com.gmoon.eventdriveninvalidate.cache;

import java.util.Arrays;
import java.util.stream.Collectors;

import org.springframework.util.Assert;

import com.gmoon.eventdriveninvalidate.config.CachePolicy;

/**
 * 지울 캐시 하나. 다른 서버로 보내는 무효화 메시지의 본문이기도 하다.
 * <p>
 * 키는 문자열로 고정한다. 로컬 캐시는 키를 {@code equals} 로 찾으므로, 메시지를 거치며 타입이 바뀌면
 * ({@code Long} 1 과 문자열 "1") 삭제가 빗나간다.
 */
public record CacheKey(CachePolicy policy, String key) {

	private static final String DELIMITER = ":";

	public CacheKey {
		Assert.notNull(policy, "cache policy must not be null");
		Assert.hasText(key, "cache key must not be empty");
	}

	public static CacheKey of(CachePolicy policy, Object... parts) {
		return new CacheKey(policy, keyOf(parts));
	}

	/**
	 * 조회 쪽 키 생성기와 무효화 쪽이 함께 쓰는 유일한 키 변환이다.
	 */
	public static String keyOf(Object... parts) {
		return Arrays.stream(parts)
			 .map(String::valueOf)
			 .collect(Collectors.joining(DELIMITER));
	}

	public String cacheName() {
		return policy.cacheName();
	}
}
