package com.gmoon.eventdriveninvalidate.cache;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

/**
 * 한 서버가 받은 무효화 메시지를 기록한다. 테스트가 "여기까지 처리됐다" 를 확인하는 데 쓴다.
 */
final class ReceivedInvalidations implements MessageListener {

	private final Set<CacheKey> received = ConcurrentHashMap.newKeySet();

	@Override
	public void onMessage(Message message, byte[] pattern) {
		received.add(InvalidationMessages.decode(message.getBody()));
	}

	boolean contains(CacheKey cacheKey) {
		return received.contains(cacheKey);
	}
}
