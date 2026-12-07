package com.gmoon.eventdriveninvalidate.config;

import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.springframework.context.annotation.Configuration;

import com.gmoon.eventdriveninvalidate.cache.InvalidationPublisher;

import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;

/**
 * 하이버네이트 엔티티 이벤트를 무효화 방송에 잇는다.
 */
@Configuration
@RequiredArgsConstructor
public class JpaConfig {

	private final EntityManagerFactory entityManagerFactory;
	private final InvalidationPublisher invalidationPublisher;

	/**
	 * 하이버네이트 리스너는 스프링이 아니라 하이버네이트의 {@link EventListenerRegistry} 에 붙여야 호출된다.
	 */
	@PostConstruct
	public void registerInvalidationPublisher() {
		EventListenerRegistry registry = entityManagerFactory.unwrap(SessionFactoryImplementor.class)
			 .getServiceRegistry()
			 .getService(EventListenerRegistry.class);

		registry.appendListeners(EventType.POST_INSERT, invalidationPublisher);
		registry.appendListeners(EventType.POST_UPDATE, invalidationPublisher);
		registry.appendListeners(EventType.POST_DELETE, invalidationPublisher);
	}
}
