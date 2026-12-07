package com.gmoon.eventdriveninvalidate.cache;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 다른 서버(자기 자신 포함)가 방송한 무효화를 받아 이 서버의 로컬 캐시를 지운다.
 * <p>
 * pub/sub 은 메시지를 보관하지 않는다. 구독이 끊긴 동안 방송된 무효화는 다시 오지 않고,
 * 무엇을 놓쳤는지도 알 수 없다. 그래서 구독이 (다시) 확인될 때마다 로컬 캐시를 전부 비운다.
 * <p>
 * 구독 확인은 {@link SubscriptionListener} 로 받는다. {@code RedisMessageListenerContainer} 는
 * 메시지 리스너가 이 인터페이스도 구현하면 구독 확인을 전달하고, Lettuce 가 끊긴 연결을 다시 맺어
 * 채널을 다시 구독할 때도 같은 확인이 온다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InvalidationSubscriber implements MessageListener, SubscriptionListener {

	private final CacheManager cacheManager;

	/**
	 * 형식이 맞지 않는 메시지(다른 버전의 서버, 잘못된 발행)는 버린다. 예외를 던져도 다시 오지 않는다.
	 */
	@Override
	public void onMessage(Message message, byte[] pattern) {
		try {
			evict(InvalidationMessages.decode(message.getBody()));
		} catch (RuntimeException e) {
			log.warn("Ignored invalidation message that cannot be applied.", e);
		}
	}

	@Override
	public void onChannelSubscribed(byte[] channel, long count) {
		for (String cacheName : cacheManager.getCacheNames()) {
			Cache cache = cacheManager.getCache(cacheName);
			if (cache != null) {
				cache.clear();
			}
		}
		log.info("Subscribed to the invalidation channel. Cleared local caches to drop changes missed while unsubscribed.");
	}

	private void evict(CacheKey cacheKey) {
		Cache cache = cacheManager.getCache(cacheKey.cacheName());
		if (cache != null) {
			cache.evict(cacheKey.key());
		}
	}
}
