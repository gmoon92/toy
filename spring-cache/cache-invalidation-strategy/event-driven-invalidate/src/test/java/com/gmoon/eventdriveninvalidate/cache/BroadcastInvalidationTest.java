package com.gmoon.eventdriveninvalidate.cache;

import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.SoftAssertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.RedisClientInfo;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.gmoon.cacheinvalidation.test.IntegrationTest;
import com.gmoon.cacheinvalidation.test.SeparateTransaction;
import com.gmoon.eventdriveninvalidate.config.CachePolicy;
import com.gmoon.eventdriveninvalidate.config.ServiceCacheProperties;
import com.gmoon.eventdriveninvalidate.user.User;
import com.gmoon.eventdriveninvalidate.user.UserCommandService;
import com.gmoon.eventdriveninvalidate.user.UserQueryService;
import com.gmoon.eventdriveninvalidate.user.UserView;

import jakarta.persistence.EntityManager;

/**
 * 서버 두 대가 각자 로컬 캐시를 두고, Redis pub/sub 으로 무효화를 주고받는다.
 * 이 테스트의 컨텍스트가 "이 서버", {@link OtherServer} 가 "다른 서버" 다.
 * <p>
 * 방송은 비동기로 온다. "방송이 오지 않았다" 를 확인할 때는 시간을 재지 않고 장벽을 쓴다.
 * 이 서버가 새 사용자(표시)를 등록해 방송을 하나 더 보내고, 다른 서버가 그 방송을 처리할 때까지 기다린다.
 * 이 서버의 발행은 같은 Redis 연결로 순서대로 나가고, 다른 서버는 메시지를 한 스레드에서 도착 순서대로 처리한다.
 * 그래서 표시가 처리됐다면 그보다 앞선 방송도 이미 처리됐다.
 */
@IntegrationTest
@DisplayName("로컬 캐시를 방송으로 무효화")
class BroadcastInvalidationTest {

	private static final String ORIGINAL_EMAIL = "alice@mail.com";
	private static final String CHANGED_EMAIL = "alice.changed@mail.com";
	private static final Duration WAIT = Duration.ofSeconds(5);
	/**
	 * 방송·재구독으로 지워졌는지 확인할 때의 대기 상한. 로컬 TTL({@link CachePolicy#USER} 3초)보다 짧아야
	 * TTL 만료로 지워진 것과 구분된다. 캐시는 {@link #setUp()} 에서 채우므로 TTL 은 그때부터 흐른다.
	 */
	private static final Duration SHORTER_THAN_TTL = Duration.ofMillis(1500);

	private static OtherServer otherServer;
	private static final ReceivedInvalidations receivedByOtherServer = new ReceivedInvalidations();

	@Autowired UserCommandService userCommandService;
	@Autowired UserQueryService userQueryService;
	@Autowired CacheManager cacheManager;
	@Autowired RedisMessageListenerContainer listenerContainer;
	@Autowired TransactionTemplate transactionTemplate;
	@Autowired EntityManager entityManager;
	@Autowired ApplicationEventPublisher eventPublisher;
	@MockitoSpyBean StringRedisTemplate redisTemplate;

	private Long userId;

	@BeforeAll
	static void startOtherServer(@Autowired ApplicationContext context) throws Exception {
		otherServer = OtherServer.startSharingWith(context);
		String channel = context.getBean(ServiceCacheProperties.class).invalidation().channel();
		otherServer.bean(RedisMessageListenerContainer.class)
			 .addMessageListener(receivedByOtherServer, ChannelTopic.of(channel));
	}

	@AfterAll
	static void stopOtherServer() {
		otherServer.close();
	}

	@BeforeEach
	void setUp() {
		userId = userCommandService.register("alice-" + System.nanoTime(), ORIGINAL_EMAIL);
		awaitEarlierBroadcastsHandled();
		cacheOnBothServers(userId);
	}

	@AfterEach
	void restartStoppedSubscriptions() {
		listenerContainer.start();
		otherServer.bean(RedisMessageListenerContainer.class).start();
	}

	@Nested
	@DisplayName("다른 서버에 알리지 않으면")
	class WhenNotBroadcast {

		@Test
		@DisplayName("이 서버에서 지워도 다른 서버의 로컬 캐시에는 옛 값이 남는다")
		void otherServerKeepsStaleValue() {
			transactionTemplate.executeWithoutResult(status -> bulkUpdateEmail(userId, CHANGED_EMAIL));
			cacheManager.getCache(CachePolicy.Name.USER).evict(CacheKey.keyOf(userId));

			assertSoftly(softly -> {
				softly.assertThat(userQueryService.findById(userId).email())
					 .as("지운 서버는 DB 를 다시 읽는다")
					 .isEqualTo(CHANGED_EMAIL);
				softly.assertThat(otherServerQuery().findById(userId).email())
					 .as("로컬 캐시는 서버마다 따로라 다른 서버의 사본은 그대로다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});
		}
	}

	@Nested
	@DisplayName("커밋되면")
	class WhenCommitted {

		@Test
		@DisplayName("방송을 받은 다른 서버도 로컬 캐시를 지우고 새 값을 읽는다")
		void otherServerReadsChangedValue() {
			userCommandService.changeEmail(userId, CHANGED_EMAIL);

			Awaitility.await()
				 .atMost(SHORTER_THAN_TTL)
				 .untilAsserted(() -> assertThat(otherServerQuery().findById(userId).email())
					  .isEqualTo(CHANGED_EMAIL));
		}

		@Test
		@DisplayName("쓴 서버는 방송이 돌아오기를 기다리지 않고 바로 새 값을 읽는다")
		void writingServerReadsChangedValueImmediately() {
			listenerContainer.stop();

			userCommandService.changeEmail(userId, CHANGED_EMAIL);

			assertThat(userQueryService.findById(userId).email())
				 .as("구독을 멈춰 자기 방송을 받지 못해도, 커밋 직후 자기 로컬 캐시를 직접 지운다")
				 .isEqualTo(CHANGED_EMAIL);
		}
	}

	@Nested
	@DisplayName("롤백되면")
	class WhenRolledBack {

		@Test
		@DisplayName("방송하지 않아 다른 서버는 기존 값을 계속 쓴다")
		void doesNotBroadcast() {
			transactionTemplate.executeWithoutResult(status -> {
				entityManager.find(User.class, userId).changeEmail(CHANGED_EMAIL);
				entityManager.flush();
				status.setRollbackOnly();
			});

			awaitEarlierBroadcastsHandled();

			assertThat(cachedEmailOnOtherServer(userId))
				 .as("flush 로 엔티티 이벤트가 왔어도 롤백이면 알리지 않는다")
				 .isEqualTo(ORIGINAL_EMAIL);
		}
	}

	@Nested
	@DisplayName("변경한 트랜잭션이 아직 열려 있으면")
	class WhenTransactionStillOpen {

		@Test
		@DisplayName("커밋 전에는 방송하지 않고 커밋 후에 방송한다")
		void broadcastsOnlyAfterCommit() {
			transactionTemplate.executeWithoutResult(status -> {
				entityManager.find(User.class, userId).changeEmail(CHANGED_EMAIL);
				entityManager.flush();

				SeparateTransaction.read(() -> {
					awaitEarlierBroadcastsHandled();
					return null;
				});

				assertThat(cachedEmailOnOtherServer(userId))
					 .as("커밋 전에 지우면 다른 서버가 아직 옛 값인 DB 를 읽어 다시 캐시한다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});

			Awaitility.await()
				 .atMost(SHORTER_THAN_TTL)
				 .untilAsserted(() -> assertThat(otherServerQuery().findById(userId).email())
					  .isEqualTo(CHANGED_EMAIL));
		}
	}

	@Nested
	@DisplayName("방송 발행이 실패하면")
	class WhenBroadcastFails {

		@Test
		@DisplayName("쓴 서버만 새 값을 읽고, 다른 서버는 로컬 TTL 이 지날 때까지 옛 값을 읽는다")
		void otherServerKeepsStaleValueUntilLocalTtl() {
			doThrow(new RedisConnectionFailureException("redis is down"))
				 .doCallRealMethod()
				 .when(redisTemplate).convertAndSend(anyString(), any(Object.class));

			userCommandService.changeEmail(userId, CHANGED_EMAIL);
			awaitEarlierBroadcastsHandled();

			assertSoftly(softly -> {
				softly.assertThat(userQueryService.findById(userId).email())
					 .as("발행 실패는 커밋을 되돌리지 않고, 자기 로컬 캐시는 지운다")
					 .isEqualTo(CHANGED_EMAIL);
				softly.assertThat(cachedEmailOnOtherServer(userId))
					 .as("다른 서버에는 알려지지 않는다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});
			Awaitility.await()
				 .atMost(CachePolicy.USER.ttl().plus(WAIT))
				 .untilAsserted(() -> assertThat(otherServerQuery().findById(userId).email())
					  .as("로컬 TTL 이 옛 값이 보이는 시간의 상한이다")
					  .isEqualTo(CHANGED_EMAIL));
		}
	}

	@Nested
	@DisplayName("다른 서버의 구독이 끊긴 동안 바뀌면")
	class WhenOtherServerUnsubscribed {

		@Test
		@DisplayName("방송을 놓쳐 옛 값이 남고, 다시 구독할 때 로컬 캐시를 비워 새 값을 읽는다")
		void clearsLocalCacheOnResubscribe() {
			RedisMessageListenerContainer otherContainer = otherServer.bean(RedisMessageListenerContainer.class);
			otherContainer.stop();

			userCommandService.changeEmail(userId, CHANGED_EMAIL);

			assertThat(cachedEmailOnOtherServer(userId))
				 .as("pub/sub 은 메시지를 보관하지 않으므로 구독하지 않는 동안의 방송은 사라진다")
				 .isEqualTo(ORIGINAL_EMAIL);

			cacheOnOtherServer(userId);
			otherContainer.start();

			Awaitility.await()
				 .atMost(SHORTER_THAN_TTL)
				 .untilAsserted(() -> assertThat(cachedEmailOnOtherServer(userId))
					  .as("놓친 방송이 무엇인지 모르므로 구독이 확인되면 로컬 캐시를 전부 비운다")
					  .isNull());
			assertThat(otherServerQuery().findById(userId).email()).isEqualTo(CHANGED_EMAIL);
		}

		@Test
		@DisplayName("연결이 끊겼다가 Lettuce 가 다시 구독할 때도 로컬 캐시를 비운다")
		void clearsLocalCacheWhenConnectionIsRestored() {
			cacheOnOtherServer(userId);

			int killed = killOtherServerSubscriptionConnection();

			assertThat(killed).as("다른 서버의 구독 연결을 찾아 끊어야 한다").isPositive();
			Awaitility.await()
				 .atMost(SHORTER_THAN_TTL)
				 .untilAsserted(() -> assertThat(cachedEmailOnOtherServer(userId))
					  .as("드라이버가 연결을 다시 맺어 구독을 복구하면 같은 구독 확인이 온다")
					  .isNull());
		}

		/**
		 * 같은 Redis 를 쓰는 다른 테스트에 영향을 주지 않도록, 다른 서버의 연결 중 채널을 구독한 것만 주소로 끊는다.
		 */
		private int killOtherServerSubscriptionConnection() {
			List<RedisClientInfo> clients = redisTemplate.execute(
				 (RedisCallback<List<RedisClientInfo>>)connection -> connection.serverCommands().getClientList());
			List<String> subscriptionAddresses = clients.stream()
				 .filter(client -> OtherServer.CLIENT_NAME.equals(client.getName()))
				 .filter(client -> client.getChannelSubscribtions() > 0)
				 .map(RedisClientInfo::getAddressPort)
				 .toList();
			subscriptionAddresses.forEach(address -> redisTemplate.execute((RedisCallback<Void>)connection -> {
				RedisServerCommands commands = connection.serverCommands();
				int separator = address.lastIndexOf(':');
				commands.killClient(address.substring(0, separator), Integer.parseInt(address.substring(separator + 1)));
				return null;
			}));
			return subscriptionAddresses.size();
		}
	}

	@Nested
	@DisplayName("벌크 UPDATE 로 바꾸면")
	class WhenChangedByBulkUpdate {

		@Test
		@DisplayName("엔티티 이벤트가 없어 어느 서버에도 알려지지 않는다")
		void doesNotBroadcastWithoutEntityEvent() {
			transactionTemplate.executeWithoutResult(status -> bulkUpdateEmail(userId, CHANGED_EMAIL));
			awaitEarlierBroadcastsHandled();

			assertSoftly(softly -> {
				softly.assertThat(userQueryService.findById(userId).email())
					 .as("영속성 컨텍스트를 거치지 않아 하이버네이트가 엔티티 이벤트를 만들지 않는다")
					 .isEqualTo(ORIGINAL_EMAIL);
				softly.assertThat(cachedEmailOnOtherServer(userId)).isEqualTo(ORIGINAL_EMAIL);
			});
		}

		@Test
		@DisplayName("바뀐 엔티티를 발행하면 같은 리스너가 모든 서버에 알린다")
		void broadcastsPublishedEntity() {
			transactionTemplate.executeWithoutResult(status -> {
				bulkUpdateEmail(userId, CHANGED_EMAIL);
				eventPublisher.publishEvent(entityManager.find(User.class, userId));
			});

			Awaitility.await()
				 .atMost(SHORTER_THAN_TTL)
				 .untilAsserted(() -> assertThat(otherServerQuery().findById(userId).email())
					  .isEqualTo(CHANGED_EMAIL));
		}
	}

	private void cacheOnBothServers(Long id) {
		userQueryService.findById(id);
		cacheOnOtherServer(id);
	}

	private void cacheOnOtherServer(Long id) {
		otherServerQuery().findById(id);
	}

	private UserQueryService otherServerQuery() {
		return otherServer.bean(UserQueryService.class);
	}

	/**
	 * 다른 서버의 로컬 캐시에 든 값을 조회 없이 읽는다. 없으면 {@code null}.
	 */
	private String cachedEmailOnOtherServer(Long id) {
		Cache cache = otherServer.bean(CacheManager.class).getCache(CachePolicy.Name.USER);
		Cache.ValueWrapper cached = cache.get(CacheKey.keyOf(id));
		return cached == null ? null : ((UserView)cached.get()).email();
	}

	/**
	 * 새 사용자를 등록해 표시 방송을 보내고, 다른 서버가 그것을 처리할 때까지 기다린다.
	 * 새 사용자라 그 키의 방송은 이것 하나뿐이다.
	 */
	private void awaitEarlierBroadcastsHandled() {
		Long markerId = userCommandService.register("marker-" + System.nanoTime(), "marker@mail.com");
		CacheKey marker = CacheKey.of(CachePolicy.USER, markerId);
		Awaitility.await()
			 .atMost(WAIT)
			 .until(() -> receivedByOtherServer.contains(marker));
	}

	private void bulkUpdateEmail(Long id, String email) {
		entityManager.createQuery("update User u set u.email = :email where u.id = :id")
			 .setParameter("email", email)
			 .setParameter("id", id)
			 .executeUpdate();
	}
}
