package com.gmoon.eventdriveninvalidate.cache;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 무효화 메시지를 JSON 으로 바꾸고 되돌린다.
 * <p>
 * 메시지 타입을 {@link CacheKey} 로 고정한다. 타입 정보를 메시지에 싣지 않으므로
 * 채널에 들어온 임의의 클래스를 역직렬화하지 않는다.
 * 애플리케이션의 {@link ObjectMapper} 를 공유하지 않는다. 전역 설정이 바뀌면 다른 버전의 서버와 메시지 형식이 어긋난다.
 * <p>
 * 모르는 필드는 무시한다. 롤링 배포 중에는 새 버전 서버의 메시지를 옛 버전 서버가 받는다.
 * 새 버전이 필드를 더했다고 옛 서버가 메시지를 버리면, 그 서버는 로컬 TTL 이 지날 때까지 옛 값을 낸다.
 */
final class InvalidationMessages {

	private static final ObjectMapper MAPPER = new ObjectMapper()
		 .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

	private InvalidationMessages() {
	}

	static String encode(CacheKey cacheKey) {
		try {
			return MAPPER.writeValueAsString(cacheKey);
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("Cannot encode invalidation message: " + cacheKey, e);
		}
	}

	static CacheKey decode(byte[] body) {
		try {
			return MAPPER.readValue(body, CacheKey.class);
		} catch (IOException e) {
			throw new IllegalArgumentException("Cannot decode invalidation message", e);
		}
	}
}
