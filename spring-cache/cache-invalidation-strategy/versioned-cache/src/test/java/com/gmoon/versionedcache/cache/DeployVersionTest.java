package com.gmoon.versionedcache.cache;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.cache.CacheProperties;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

import com.gmoon.cacheinvalidation.test.IntegrationTest;
import com.gmoon.versionedcache.config.CachePolicy;
import com.gmoon.versionedcache.config.VersionGroup;
import com.gmoon.versionedcache.member.MemberView;

/**
 * 키 접두사에 넣은 모듈 버전(배포 버전)이 무엇을 바꾸고 무엇을 못 바꾸는지 고정한다.
 * <p>
 * 버전이 다른 두 배포를, 접두사만 다른 캐시 관리자 둘로 흉내 낸다. 실제로는 인스턴스마다 자기 빌드의 버전으로 접두사를 정한다.
 */
@IntegrationTest
@DisplayName("배포 버전 접두사")
class DeployVersionTest {

	private static final String BUILD_KEY_PREFIX = "cache-versioned-cache-test:";
	private static final String SIMULATION_KEY_PREFIX = "cache-versioned-cache-deploy-test:";
	private static final String OLD_RELEASE = "1.0.0";
	private static final String NEW_RELEASE = "1.1.0";
	private static final String ORIGINAL_PLAN = "basic";

	@Autowired CacheManager cacheManager;
	@Autowired CacheProperties cacheProperties;
	@Autowired RedisConnectionFactory connectionFactory;
	@Autowired StringRedisTemplate redisTemplate;

	private final Long teamId = System.nanoTime();
	private final Long memberId = 1L;

	@AfterEach
	void deleteSimulatedKeys() {
		Set<String> keys = redisTemplate.keys(SIMULATION_KEY_PREFIX + "*");
		if (!keys.isEmpty()) {
			redisTemplate.delete(keys);
		}
	}

	@Nested
	@DisplayName("빌드하면")
	class WhenBuilt {

		@Test
		@DisplayName("키 접두사에 모듈 버전이 들어간다")
		void putsModuleVersionInKeyPrefix() {
			String moduleVersion = System.getProperty("cache.version");
			RedisCache memberCache = (RedisCache)cacheManager.getCache(CachePolicy.Name.MEMBER);

			assertThat(memberCache.getCacheConfiguration().getKeyPrefixFor(CachePolicy.Name.MEMBER))
				 .as("build.gradle 이 설정 파일의 @cache.version@ 을 모듈 버전으로 바꾼다. 모듈 버전만 올리면 키가 바뀐다")
				 .isEqualTo(BUILD_KEY_PREFIX + moduleVersion + ":" + CachePolicy.Name.MEMBER + "::");
		}
	}

	@Nested
	@DisplayName("버전을 올려 배포하면")
	class WhenNewReleaseDeployed {

		@Test
		@DisplayName("이전 버전이 쓴 값을 읽지 않는다")
		void ignoresValuesWrittenByOldRelease() {
			Cache oldRelease = memberCacheOf(OLD_RELEASE);
			Cache newRelease = memberCacheOf(NEW_RELEASE);
			String key = "team:%d:v0:%d".formatted(teamId, memberId);

			oldRelease.put(key, memberView());

			assertThat(newRelease.get(key))
				 .as("값 형식이 바뀌었어도 새 버전은 옛 형식의 값을 읽지 않고 MISS 로 처리한다")
				 .isNull();
		}

		@Test
		@DisplayName("같은 버전끼리는 캐시를 함께 쓴다")
		void sharesValuesWithinRelease() {
			Cache oneInstance = memberCacheOf(NEW_RELEASE);
			Cache anotherInstance = memberCacheOf(NEW_RELEASE);
			String key = "team:%d:v0:%d".formatted(teamId, memberId);

			oneInstance.put(key, memberView());

			assertThat(anotherInstance.get(key, MemberView.class))
				 .as("버전이 같으면 접두사가 같다")
				 .isNotNull();
		}
	}

	@Nested
	@DisplayName("이전 버전으로 롤백하면")
	class WhenRolledBackToOldRelease {

		@Test
		@DisplayName("같은 접두사를 다시 쓰면 새 버전 동안 바뀐 데이터의 옛 캐시를 읽는다")
		void readsStaleValueLeftUnderOldPrefix() {
			String key = "team:%d:v0:%d".formatted(teamId, memberId);
			memberCacheOf(OLD_RELEASE).put(key, memberView());
			memberCacheOf(NEW_RELEASE).evict(key);

			Cache rolledBack = memberCacheOf(OLD_RELEASE);

			assertThat(rolledBack.get(key, MemberView.class))
				 .as("새 버전 동안의 무효화는 새 접두사 키만 지웠다. 옛 접두사 키는 TTL 이 남아 있으면 그대로라, 롤백한 서버가 그 값을 읽는다")
				 .isNotNull()
				 .extracting(MemberView::teamPlan)
				 .isEqualTo(ORIGINAL_PLAN);
		}

		@Test
		@DisplayName("롤백도 새 접두사로 하면 옛 캐시를 읽지 않는다")
		void ignoresOldValuesWithFreshPrefix() {
			String key = "team:%d:v0:%d".formatted(teamId, memberId);
			memberCacheOf(OLD_RELEASE).put(key, memberView());

			Cache rolledBack = memberCacheOf(OLD_RELEASE + "-rollback1");

			assertThat(rolledBack.get(key))
				 .as("롤백을 새 배포로 다루면 옛 접두사에 남은 값을 피한다")
				 .isNull();
		}
	}

	@Nested
	@DisplayName("옛·새 버전이 같은 Redis 를 함께 쓰는 롤링 배포 중 옛 버전이 데이터 버전을 올리면")
	class WhenOldReleaseIncreasesDataVersionDuringRollout {

		@Test
		@DisplayName("새 버전 인스턴스는 옛 값을 계속 읽는다")
		void newReleaseKeepsReadingStaleValue() {
			CacheVersions oldReleaseVersions = cacheVersionsOf(OLD_RELEASE);
			CacheVersions newReleaseVersions = cacheVersionsOf(NEW_RELEASE);
			Cache newRelease = memberCacheOf(NEW_RELEASE);
			newRelease.put(memberKeyOf(newReleaseVersions), memberView());

			oldReleaseVersions.increase(teamVersionKey());

			assertThat(newRelease.get(memberKeyOf(newReleaseVersions), MemberView.class))
				 .as("데이터 버전도 배포 버전 접두사 아래에 있다. 옛 버전이 올린 데이터 버전은 새 버전의 키에 닿지 않는다")
				 .isNotNull()
				 .extracting(MemberView::teamPlan)
				 .isEqualTo(ORIGINAL_PLAN);
		}
	}

	private Cache memberCacheOf(String release) {
		RedisCacheConfiguration configuration = RedisCacheConfiguration.defaultCacheConfig()
			 .prefixCacheNameWith(keyPrefixOf(release))
			 .entryTtl(Duration.ofMinutes(1))
			 .serializeValuesWith(SerializationPair.fromSerializer(new Jackson2JsonRedisSerializer<>(MemberView.class)));
		RedisCacheManager releaseCacheManager = RedisCacheManager.builder(RedisCacheWriter.nonLockingRedisCacheWriter(connectionFactory))
			 .cacheDefaults(configuration)
			 .initialCacheNames(Set.of(CachePolicy.Name.MEMBER))
			 .build();
		releaseCacheManager.afterPropertiesSet();
		return releaseCacheManager.getCache(CachePolicy.Name.MEMBER);
	}

	private CacheVersions cacheVersionsOf(String release) {
		CacheProperties releaseProperties = new CacheProperties();
		releaseProperties.getRedis().setKeyPrefix(keyPrefixOf(release));
		return new CacheVersions(redisTemplate, releaseProperties);
	}

	private String memberKeyOf(CacheVersions releaseVersions) {
		return "team:%d:v%d:%d".formatted(teamId, releaseVersions.current(teamVersionKey()), memberId);
	}

	private VersionKey teamVersionKey() {
		return VersionKey.of(VersionGroup.TEAM, teamId);
	}

	private String keyPrefixOf(String release) {
		return SIMULATION_KEY_PREFIX + release + ":";
	}

	private MemberView memberView() {
		return new MemberView(memberId, "member", teamId, ORIGINAL_PLAN);
	}
}
