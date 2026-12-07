package com.gmoon.eventdriveninvalidate.config;

import static org.assertj.core.api.Assertions.*;

import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;
import org.springframework.cache.interceptor.KeyGenerator;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Policy;
import com.gmoon.cacheinvalidation.test.IntegrationTest;
import com.gmoon.eventdriveninvalidate.cache.CacheKey;

@IntegrationTest
@DisplayName("로컬 캐시 설정")
class CacheConfigTest {

	@Autowired CacheManager cacheManager;
	@Autowired @Qualifier(CacheConfig.STRING_KEY) KeyGenerator stringKey;

	@Nested
	@DisplayName("캐시 이름은")
	class CacheNames {

		@Test
		@DisplayName("정책에 선언한 것만 있다")
		void onlyDeclaredPolicies() {
			assertThat(cacheManager.getCacheNames())
				 .containsExactlyInAnyOrderElementsOf(Arrays.stream(CachePolicy.values()).map(CachePolicy::cacheName).toList());
		}

		@Test
		@DisplayName("선언하지 않은 이름으로 찾으면 새로 만들지 않는다")
		void doesNotCreateUndeclaredCache() {
			assertThat(cacheManager.getCache("USR"))
				 .as("동적 생성이면 오타 난 이름이 TTL·최대 개수 없는 캐시로 조용히 생긴다")
				 .isNull();
		}
	}

	@Nested
	@DisplayName("정책의 TTL 과 최대 개수는")
	class PolicyLimits {

		@Test
		@DisplayName("Caffeine 캐시에 그대로 걸린다")
		void appliedToNativeCache() {
			for (CachePolicy policy : CachePolicy.values()) {
				Policy<Object, Object> nativePolicy = nativeCache(policy).policy();

				assertThat(nativePolicy.expireAfterWrite().orElseThrow().getExpiresAfter())
					 .as("%s 의 TTL", policy)
					 .isEqualTo(policy.ttl());
				assertThat(nativePolicy.eviction().orElseThrow().getMaximum())
					 .as("%s 의 최대 개수", policy)
					 .isEqualTo(policy.maximumSize());
			}
		}

		@SuppressWarnings("unchecked")
		private Cache<Object, Object> nativeCache(CachePolicy policy) {
			return (Cache<Object, Object>)cacheManager.getCache(policy.cacheName()).getNativeCache();
		}
	}

	@Nested
	@DisplayName("조회 키 생성기는")
	class StringKeyGenerator {

		@Test
		@DisplayName("무효화 키와 같은 문자열을 만든다")
		void matchesInvalidationKey() throws NoSuchMethodException {
			Object generated = stringKey.generate(this, Object.class.getMethod("toString"), 1L);

			assertThat(generated)
				 .as("메시지를 거쳐 온 키와 타입까지 같아야 로컬 캐시에서 지워진다")
				 .isEqualTo(CacheKey.of(CachePolicy.USER, 1L).key())
				 .isInstanceOf(String.class);
		}
	}
}
