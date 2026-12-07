package com.gmoon.eventdriveninvalidate.config;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@DisplayName("캐시 설정 바인딩")
class ServiceCachePropertiesTest {

	@Nested
	@DisplayName("채널을 적으면")
	class WhenDeclared {

		@Test
		@DisplayName("적은 값 그대로 선다")
		void bindsAsDeclared() {
			ServiceCacheProperties properties = bind(Map.of("service.cache.invalidation.channel", "my-app:cache-invalidation"));

			assertThat(properties.invalidation().channel()).isEqualTo("my-app:cache-invalidation");
		}
	}

	@Nested
	@DisplayName("설정을 아예 적지 않으면")
	class WhenNothingDeclared {

		@Test
		@DisplayName("빠진 블록을 알려 주며 기동을 막는다")
		void rejectsNamingMissingBlock() {
			assertThatThrownBy(() -> bind(Map.of()))
				 .as("기본 채널로 메우면 같은 Redis 를 쓰는 다른 애플리케이션과 채널이 겹칠 수 있다")
				 .rootCause()
				 .hasMessageContaining("service.cache.invalidation must be declared");
		}
	}

	@Nested
	@DisplayName("채널이 비어 있으면")
	class WhenChannelBlank {

		@Test
		@DisplayName("기동을 막는다")
		void rejectsAtStartup() {
			assertThatThrownBy(() -> bind(Map.of("service.cache.invalidation.channel", " ")))
				 .rootCause()
				 .hasMessageContaining("service.cache.invalidation.channel must be declared");
		}
	}

	private static ServiceCacheProperties bind(Map<String, String> source) {
		return new Binder(new MapConfigurationPropertySource(source))
			 .bindOrCreate("service.cache", ServiceCacheProperties.class);
	}
}
