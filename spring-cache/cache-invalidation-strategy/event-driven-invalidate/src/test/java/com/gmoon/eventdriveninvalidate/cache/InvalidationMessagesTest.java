package com.gmoon.eventdriveninvalidate.cache;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.gmoon.eventdriveninvalidate.config.CachePolicy;

@DisplayName("무효화 메시지")
class InvalidationMessagesTest {

	@Nested
	@DisplayName("보낸 키는")
	class WhenEncoded {

		@Test
		@DisplayName("받는 쪽에서 같은 키로 되돌아온다")
		void roundTrips() {
			CacheKey cacheKey = CacheKey.of(CachePolicy.USER, 1L);

			CacheKey decoded = InvalidationMessages.decode(bytes(InvalidationMessages.encode(cacheKey)));

			assertThat(decoded).isEqualTo(cacheKey);
		}

		@Test
		@DisplayName("타입 정보를 싣지 않는다")
		void carriesNoTypeInformation() {
			String message = InvalidationMessages.encode(CacheKey.of(CachePolicy.USER, 1L));

			assertThat(message)
				 .as("받는 쪽이 메시지에 적힌 클래스를 만들지 않게 한다")
				 .doesNotContain("@class", CacheKey.class.getName());
		}
	}

	@Nested
	@DisplayName("새 버전 서버가 필드를 더한 메시지는")
	class WhenNewerFormat {

		@Test
		@DisplayName("모르는 필드를 무시하고 받는다")
		void ignoresUnknownFields() {
			byte[] message = bytes("{\"policy\":\"USER\",\"key\":\"1\",\"reason\":\"EMAIL_CHANGED\"}");

			assertThat(InvalidationMessages.decode(message))
				 .as("롤링 배포 중 옛 서버가 새 형식 메시지를 버리면 로컬 TTL 까지 옛 값을 낸다")
				 .isEqualTo(CacheKey.of(CachePolicy.USER, 1L));
		}
	}

	@Nested
	@DisplayName("모르는 캐시를 가리키는 메시지는")
	class WhenUnknownPolicy {

		@Test
		@DisplayName("되돌리지 못한다고 알린다")
		void rejects() {
			byte[] message = bytes("{\"policy\":\"ORDER\",\"key\":\"1\"}");

			assertThatThrownBy(() -> InvalidationMessages.decode(message))
				 .as("다른 버전의 서버가 보낸 메시지일 수 있다. 구독자는 이 예외를 받아 메시지를 버린다")
				 .isInstanceOf(IllegalArgumentException.class);
		}
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}
}
