package com.gmoon.eventdriveninvalidate.cache;

import java.util.Set;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.gmoon.eventdriveninvalidate.config.JpaEntityEventListener;
import com.gmoon.eventdriveninvalidate.config.ServiceCacheProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * 엔티티가 바뀌었다는 신호를 받아, 커밋 후에 이 서버의 로컬 캐시를 지우고 다른 서버에 무효화를 방송한다.
 * <p>
 * 신호원은 둘이다. 영속성 컨텍스트를 거친 변경은 하이버네이트 엔티티 이벤트로 받고,
 * JPA 를 거치지 않은 쓰기(벌크 연산 등)는 직접 발행한 엔티티로 받는다. 벌크 연산은 발행하지 않으면 방송도 없다.
 * <p>
 * 자기 서버도 채널을 구독하므로 방송을 다시 받지만, 메시지는 비동기로 오므로 자기 로컬 캐시는 바로 지운다.
 * 그래야 쓰기 직후 같은 서버의 조회가 옛 값을 보지 않는다. 두 번 지워도 결과는 같다.
 */
@Slf4j
@Component
public class InvalidationPublisher extends JpaEntityEventListener<CacheEvictable> {

	private final CacheManager cacheManager;
	private final StringRedisTemplate redisTemplate;
	private final String channel;

	public InvalidationPublisher(
		 CacheManager cacheManager,
		 StringRedisTemplate redisTemplate,
		 ServiceCacheProperties properties
	) {
		this.cacheManager = cacheManager;
		this.redisTemplate = redisTemplate;
		this.channel = properties.invalidation().channel();
	}

	/**
	 * 신호는 flush 중이거나 커밋 직전, 즉 트랜잭션 안에서 온다. 여기서 예외가 새면 캐시 때문에 트랜잭션이 롤백되므로 삼킨다.
	 */
	@Override
	@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
	public void onEntityChanged(CacheEvictable entity) {
		try {
			invalidateAfterCommit(entity.cacheKeys());
		} catch (RuntimeException e) {
			log.warn("Failed to schedule cache invalidation. The caller's transaction is not affected.", e);
		}
	}

	private void invalidateAfterCommit(Set<CacheKey> cacheKeys) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			invalidate(cacheKeys);
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

			/**
			 * {@code afterCommit()} 이 아니라 {@code afterCompletion()} 에서 지운다.
			 * {@code afterCommit()} 의 예외는 이미 커밋한 호출자에게 전파되어 롤백으로 오해하게 만든다
			 * (spring-tx {@code TransactionSynchronizationUtils#invokeAfterCommit}).
			 */
			@Override
			public void afterCompletion(int status) {
				if (status == STATUS_COMMITTED) {
					invalidate(cacheKeys);
				}
			}
		});
	}

	private void invalidate(Set<CacheKey> cacheKeys) {
		for (CacheKey cacheKey : cacheKeys) {
			evictLocally(cacheKey);
			broadcast(cacheKey);
		}
	}

	private void evictLocally(CacheKey cacheKey) {
		Cache cache = cacheManager.getCache(cacheKey.cacheName());
		if (cache != null) {
			cache.evict(cacheKey.key());
		}
	}

	private void broadcast(CacheKey cacheKey) {
		try {
			redisTemplate.convertAndSend(channel, InvalidationMessages.encode(cacheKey));
		} catch (RuntimeException e) {
			log.error("Failed to broadcast invalidation of {}. Other servers keep it until the local TTL.", cacheKey, e);
		}
	}
}
