package com.gmoon.eventdriveninvalidate.config;

import java.util.List;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.KeyGenerator;
import org.springframework.cache.interceptor.LoggingCacheErrorHandler;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.gmoon.eventdriveninvalidate.cache.CacheKey;
import com.gmoon.eventdriveninvalidate.cache.InvalidationSubscriber;

/**
 * 서버 메모리에 두는 로컬 캐시(Caffeine)와, 다른 서버가 보낸 무효화를 받는 구독을 등록한다.
 * <p>
 * Redis 는 캐시 저장소로 쓰지 않는다. 서버끼리 무효화를 알리는 pub/sub 통로로만 쓴다.
 */
@Configuration
@EnableCaching
@EnableConfigurationProperties(ServiceCacheProperties.class)
public class CacheConfig implements CachingConfigurer, DisposableBean {

	/**
	 * 인자를 문자열 키로 바꾸는 키 생성기의 빈 이름. {@code @Cacheable(keyGenerator = ...)} 는 컴파일 상수만 받는다.
	 */
	public static final String STRING_KEY = "stringKey";

	/**
	 * 무효화 메시지와 구독 확인을 스레드 하나에서 도착 순서대로 처리한다.
	 * <p>
	 * 컨테이너의 기본 실행기({@code SimpleAsyncTaskExecutor})는 메시지마다 스레드를 새로 만들고 수에 제한이 없다.
	 * 벌크 변경처럼 무효화가 한꺼번에 방송되면 그만큼 스레드가 생긴다. 로컬 캐시 삭제는 짧으므로 한 스레드로 충분하다.
	 * <p>
	 * 빈으로 등록하지 않는다. {@code Executor} 빈이 하나라도 있으면 Boot 가 기본 실행기({@code applicationTaskExecutor})
	 * 자동 구성을 거둔다. 그래서 이 설정이 만들고 닫는다.
	 */
	private final ThreadPoolTaskExecutor invalidationExecutor = singleThreadExecutor();

	/**
	 * {@link CachePolicy} 에 선언한 캐시만 만든다.
	 * <p>
	 * {@link CaffeineCacheManager} 는 기본값이 동적 생성이라, 오타 난 캐시 이름도 TTL·최대 개수 없는 캐시로 조용히 만들어진다.
	 * {@code setCacheNames} 에 빈 목록을 넘기면 동적 생성이 꺼지고, 정책은 {@code registerCustomCache} 로 따로 등록한다.
	 * <p>
	 * 이 빈을 직접 등록하므로 Boot 의 캐시 자동 구성({@code spring.cache.*})은 물러난다.
	 */
	@Bean
	@Override
	public CacheManager cacheManager() {
		CaffeineCacheManager cacheManager = new CaffeineCacheManager();
		cacheManager.setCacheNames(List.of());
		for (CachePolicy policy : CachePolicy.values()) {
			cacheManager.registerCustomCache(policy.cacheName(), Caffeine.newBuilder()
				 .expireAfterWrite(policy.ttl())
				 .maximumSize(policy.maximumSize())
				 .build());
		}
		return cacheManager;
	}

	/**
	 * 로컬 캐시는 키를 {@code equals} 로 찾는다. 조회 키가 {@code Long} 이고 무효화 메시지의 키가 문자열이면
	 * 삭제가 아무것도 지우지 못한다. 조회와 무효화가 같은 변환({@link CacheKey#keyOf})을 쓰게 한다.
	 */
	@Bean(STRING_KEY)
	public KeyGenerator stringKey() {
		return (target, method, params) -> CacheKey.keyOf(params);
	}

	@Bean
	public RedisMessageListenerContainer invalidationListenerContainer(
		 RedisConnectionFactory connectionFactory,
		 InvalidationSubscriber subscriber,
		 ServiceCacheProperties properties
	) {
		RedisMessageListenerContainer container = new RedisMessageListenerContainer();
		container.setConnectionFactory(connectionFactory);
		container.setTaskExecutor(invalidationExecutor);
		container.addMessageListener(subscriber, ChannelTopic.of(properties.invalidation().channel()));
		return container;
	}

	/**
	 * 캐시 접근이 실패해도 원본 조회로 넘어가게 한다.
	 * <p>
	 * 스프링 기본 처리기({@link SimpleCacheErrorHandler})는 예외를 그대로 전파한다.
	 * {@link LoggingCacheErrorHandler} 는 기본값으로 스택 트레이스를 남기지 않아 실패 원인이 로그에서 빠진다.
	 */
	@Bean
	@Override
	public CacheErrorHandler errorHandler() {
		boolean logStackTraces = true;
		return new LoggingCacheErrorHandler(logStackTraces);
	}

	/**
	 * 컨테이너는 이 설정 빈이 만든 빈이라 먼저 소멸된다. 구독이 멈춘 뒤에 실행기를 닫는다.
	 */
	@Override
	public void destroy() {
		invalidationExecutor.shutdown();
	}

	private static ThreadPoolTaskExecutor singleThreadExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setThreadNamePrefix("cache-invalidation-");
		executor.initialize();
		return executor;
	}
}
