package com.gmoon.writeinvalidate.user;

import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.SoftAssertions.*;
import static org.mockito.BDDMockito.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;

import com.gmoon.cacheinvalidation.test.IntegrationTest;
import com.gmoon.cacheinvalidation.test.measure.DatabaseQueryCounter;
import com.gmoon.writeinvalidate.article.ArticleCommandService;
import com.gmoon.writeinvalidate.article.ArticleQueryService;
import com.gmoon.writeinvalidate.article.ArticleView;
import com.gmoon.writeinvalidate.config.CachePolicy;
import com.gmoon.cacheinvalidation.test.SeparateTransaction;

@IntegrationTest
@DisplayName("사용자 쓰기가 캐시에 미치는 영향")
class UserCommandServiceTest {

	private static final String ORIGINAL_EMAIL = "alice@mail.com";
	private static final String CHANGED_EMAIL = "alice.changed@mail.com";
	private static final String ORIGINAL_TITLE = "cache invalidation";

	@Autowired UserQueryService userQueryService;
	@Autowired UserCommandService userCommandService;
	@Autowired ArticleQueryService articleQueryService;
	@Autowired ArticleCommandService articleCommandService;
	@Autowired DatabaseQueryCounter databaseQueryCounter;
	@MockitoSpyBean CacheManager cacheManager;
	@Autowired TransactionTemplate transactionTemplate;
	@Autowired EntityManager entityManager;
	@Autowired ApplicationEventPublisher eventPublisher;

	private Long userId;
	private Long articleId;

	@BeforeEach
	void setUp() {
		cacheManager.getCache(CachePolicy.Name.USER).clear();
		cacheManager.getCache(CachePolicy.Name.ARTICLE).clear();
		userId = userCommandService.register("alice-" + System.nanoTime(), ORIGINAL_EMAIL);
		articleId = articleCommandService.publish(ORIGINAL_TITLE);
	}

	@Nested
	@DisplayName("쓰기 경로에 캐시 코드가 없어도")
	class WhenWritePathHasNoCacheCode {

		@Test
		@DisplayName("변경 후 첫 조회가 새 값을 반환한다")
		void returnsFreshValueAfterChange() {
			userQueryService.findById(userId);

			userCommandService.changeEmail(userId, CHANGED_EMAIL);

			assertThat(userQueryService.findById(userId).email())
				 .as("무효화가 서비스 메서드가 아니라 엔티티 변경에서 파생된다")
				 .isEqualTo(CHANGED_EMAIL);
		}

		@Test
		@DisplayName("무효화 뒤 첫 조회만 DB 를 한 번 읽고 이후는 캐시가 응답한다")
		void readsDatabaseOnceAfterInvalidation() {
			userQueryService.findById(userId);
			userCommandService.changeEmail(userId, CHANGED_EMAIL);

			databaseQueryCounter.reset();
			userQueryService.findById(userId);
			userQueryService.findById(userId);

			assertThat(databaseQueryCounter.executedStatementCount())
				 .as("삭제는 다시 채울 기회를 한 번 만들 뿐이다. 다음 조회부터는 다시 적재된 값을 쓴다")
				 .isEqualTo(1);
		}

		@Test
		@DisplayName("삭제된 엔티티의 캐시도 제거된다")
		void evictsCacheOfDeletedEntity() {
			userQueryService.findById(userId);

			userCommandService.unregister(userId);

			assertThat(cachedEmail())
				 .as("POST_COMMIT_DELETE 도 같은 리스너가 처리한다")
				 .isNull();
		}
	}

	@Nested
	@DisplayName("바깥 트랜잭션에 참여하면")
	class WhenJoiningOuterTransaction {

		@Test
		@DisplayName("커밋 전에는 캐시를 건드리지 않는다")
		void keepsCacheUntilOuterCommit() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);

				assertThat(cachedEmail())
					 .as("아직 커밋되지 않은 변경은 무효화 근거가 될 수 없다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});
		}

		@Test
		@DisplayName("커밋 전에 옛 값이 다시 적재되어도 stale 이 고착되지 않는다")
		void evictsValueRepopulatedBeforeCommit() {
			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);
				SeparateTransaction.read(() -> userQueryService.findById(userId));

				assertThat(cachedEmail())
					 .as("커밋 전 조회는 MISS 후 옛 값을 캐시에 적재한다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});

			assertThat(userQueryService.findById(userId).email())
				 .as("무효화가 커밋 이후이므로 커밋 전에 적재된 값까지 함께 지워진다")
				 .isEqualTo(CHANGED_EMAIL);
		}
	}

	@Nested
	@DisplayName("커밋 전에 옛 값을 읽은 조회가 커밋 후 삭제보다 늦게 적재하면")
	class WhenStaleReadLandsAfterEviction {

		private static final long WAIT_SECONDS = 5;

		private final CountDownLatch readerHoldingStaleValue = new CountDownLatch(1);
		private final CountDownLatch writerCommitted = new CountDownLatch(1);

		@Test
		@DisplayName("커밋 후 무효화로도 옛 값이 TTL 까지 남는다")
		void leavesStaleValueLoadedAfterEviction() throws Exception {
			holdCachePutUntilWriterCommits();

			CompletableFuture<UserView> reader = CompletableFuture.supplyAsync(() -> userQueryService.findById(userId));
			assertThat(readerHoldingStaleValue.await(WAIT_SECONDS, TimeUnit.SECONDS))
				 .as("조회가 DB 에서 옛 값을 읽고 캐시에 넣기 직전에 멈춰야 한다")
				 .isTrue();

			userCommandService.changeEmail(userId, CHANGED_EMAIL);
			writerCommitted.countDown();
			reader.get(WAIT_SECONDS, TimeUnit.SECONDS);

			assertThat(userQueryService.findById(userId).email())
				 .as("커밋 후 DEL 은 지울 것이 없을 때 지나갔고 옛 값은 그 뒤에 적재됐다. 무효화 시점만으로는 이 경합을 막지 못한다")
				 .isEqualTo(ORIGINAL_EMAIL);
		}

		/**
		 * 조회가 DB 를 읽은 뒤 캐시에 넣기 직전에 멈추게 한다.
		 * <p>
		 * {@code @Cacheable} 은 MISS 면 메서드를 실행한 뒤 {@code put} 한다.
		 * 그래서 {@code put} 에서 멈추면 옛 값을 읽었지만 아직 적재하지 않은 상태가 된다.
		 */
		private void holdCachePutUntilWriterCommits() {
			Cache userCache = spy(cacheManager.getCache(CachePolicy.Name.USER));
			willAnswer(invocation -> {
				readerHoldingStaleValue.countDown();
				writerCommitted.await(WAIT_SECONDS, TimeUnit.SECONDS);
				return invocation.callRealMethod();
			}).given(userCache).put(any(), any());
			willReturn(userCache).given(cacheManager).getCache(CachePolicy.Name.USER);
		}
	}

	@Nested
	@DisplayName("JPA 를 거치지 않은 변경을 직접 발행하면")
	class WhenChangeReportedByPublishing {

		@Test
		@DisplayName("같은 무효화 파이프라인이 캐시를 지운다")
		void invalidatesThroughSamePipeline() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> publishChangeOf(userId));

			assertThat(cachedEmail())
				 .as("Hibernate 를 거치지 않은 쓰기도 같은 규칙과 같은 evictor 를 통과해야 한다")
				 .isNull();
		}

		@Test
		@DisplayName("커밋 이전에는 캐시를 건드리지 않는다")
		void keepsCacheUntilCommit() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> {
				publishChangeOf(userId);

				assertThat(cachedEmail())
					 .as("AFTER_COMMIT 단계이므로 커밋 전에는 실행되지 않는다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});
		}

		@Test
		@DisplayName("같은 변경을 JPA 로도 쓰고 발행까지 해도 커밋 이후에 지워진다")
		void evictsOnceWhenSameChangeReportedByBothSources() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);
				publishChangeOf(userId);
			});

			assertThat(cachedEmail())
				 .as("두 신호원 모두 커밋 이후에 지운다")
				 .isNull();
			assertThat(userQueryService.findById(userId).email())
				 .as("지운 뒤 첫 조회는 DB 의 새 값을 읽는다")
				 .isEqualTo(CHANGED_EMAIL);
		}

		@Test
		@DisplayName("한 트랜잭션에서 같은 엔티티를 여러 번 고쳐도 마지막 값이 보인다")
		void reflectsLastValueForRepeatedChangesInSameTransaction() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);
				userCommandService.changeEmail(userId, "alice.again@mail.com");
			});

			assertThat(userQueryService.findById(userId).email())
				 .as("같은 키를 반복해서 지워도 결과는 같다")
				 .isEqualTo("alice.again@mail.com");
		}

		private void publishChangeOf(Long id) {
			eventPublisher.publishEvent(entityManager.find(User.class, id));
		}
	}

	@Nested
	@DisplayName("지연 로딩 프록시로 얻은 엔티티를 변경해도")
	class WhenEntityLoadedAsLazyProxy {

		@Test
		@DisplayName("캐시가 무효화된다")
		void evictsCacheOfProxiedEntity() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status ->
				 entityManager.getReference(User.class, userId).changeEmail(CHANGED_EMAIL));

			assertThat(cachedEmail())
				 .as("리스너가 받는 엔티티가 프록시여도 CacheEvictable 판정과 키 산출이 성립해야 한다")
				 .isNull();
		}
	}

	@Nested
	@DisplayName("새 엔티티를 저장하면")
	class WhenEntityInserted {

		@Test
		@DisplayName("커밋 전에 캐시된 '없음' 을 커밋 이후에 지운다")
		void evictsNotFoundCachedBeforeCommit() {
			Long insertedId = transactionTemplate.execute(status -> {
				Long id = userCommandService.register("bob-" + System.nanoTime(), ORIGINAL_EMAIL);
				SeparateTransaction.read(() -> userQueryService.findById(id));

				assertThat(cacheManager.getCache(CachePolicy.Name.USER).get(id))
					 .as("커밋 전 조회는 아직 보이지 않는 사용자를 '없음' 으로 캐시에 적재한다")
					 .isNotNull();
				return id;
			});

			assertThat(userQueryService.findById(insertedId))
				 .as("POST_INSERT 도 무효화 신호이므로 '없음' 이 남아 새 사용자를 가리지 않는다")
				 .isNotNull();
		}
	}

	@Nested
	@DisplayName("벌크 UPDATE 로 바꾸면")
	class WhenChangedByBulkUpdate {

		@Test
		@DisplayName("엔티티 이벤트가 없어 DB 만 바뀌고 옛 값이 남는다")
		void leavesStaleValueWithoutEntityEvent() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> bulkUpdateEmail(userId, CHANGED_EMAIL));

			assertSoftly(softly -> {
				softly.assertThat(emailInDatabase())
					 .as("벌크 UPDATE 자체는 커밋된다")
					 .isEqualTo(CHANGED_EMAIL);
				softly.assertThat(cachedEmail())
					 .as("영속성 컨텍스트를 거치지 않아 하이버네이트가 엔티티 이벤트를 만들지 않는다")
					 .isEqualTo(ORIGINAL_EMAIL);
			});
		}

		private void bulkUpdateEmail(Long id, String email) {
			entityManager.createQuery("update User u set u.email = :email where u.id = :id")
				 .setParameter("email", email)
				 .setParameter("id", id)
				 .executeUpdate();
		}

		private String emailInDatabase() {
			return transactionTemplate.execute(status -> entityManager.find(User.class, userId).getEmail());
		}
	}

	@Nested
	@DisplayName("바깥 트랜잭션이 롤백되면")
	class WhenOuterTransactionRolledBack {

		@Test
		@DisplayName("무효화가 일어나지 않는다")
		void doesNotEvictOnRollback() {
			userQueryService.findById(userId);

			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);
				status.setRollbackOnly();
			});

			assertThat(cachedEmail())
				 .as("삭제 요청은 트랜잭션 안에서 받지만 롤백이면 버린다")
				 .isEqualTo(ORIGINAL_EMAIL);
		}
	}

	private String cachedEmail() {
		UserView cached = cacheManager.getCache(CachePolicy.Name.USER)
			 .get(userId, UserView.class);
		return cached == null ? null : cached.email();
	}

	@Nested
	@DisplayName("하나의 커밋에 두 종류의 엔티티가 섞여 있으면")
	class WhenCommitMixesEntityTypes {

		@Test
		@DisplayName("CacheEvictable 구현체의 캐시만 지운다")
		void evictsOnlyCacheEvictableEntities() {
			userQueryService.findById(userId);
			articleQueryService.findById(articleId);

			transactionTemplate.executeWithoutResult(status -> {
				userCommandService.changeEmail(userId, CHANGED_EMAIL);
				articleCommandService.increaseViewCount(articleId);
			});

			assertSoftly(softly -> {
				softly.assertThat(cachedEmail())
					 .as("User 는 CacheEvictable 이므로 무효화된다")
					 .isNull();
				softly.assertThat(cachedTitle())
					 .as("Article 은 CacheEvictable 이 아니므로 리스너가 건너뛴다")
					 .isEqualTo(ORIGINAL_TITLE);
			});
		}
	}

	@Nested
	@DisplayName("무효화가 수행될 때")
	class WhenListenerInvalidates {

		@Test
		@DisplayName("무효화 대상 키를 얻으려고 DB 를 다시 읽지 않는다")
		void resolvesKeysWithoutQueryingDatabase() {
			databaseQueryCounter.reset();
			articleCommandService.increaseViewCount(articleId);
			long withoutEviction = databaseQueryCounter.executedStatementCount();

			databaseQueryCounter.reset();
			userCommandService.changeEmail(userId, CHANGED_EMAIL);
			long withEviction = databaseQueryCounter.executedStatementCount();

			assertThat(withEviction)
				 .as("이벤트의 목적은 캐시 삭제뿐이다. 키는 이미 로딩된 엔티티에서 나온다")
				 .isEqualTo(withoutEviction);
		}
	}

	@Nested
	@DisplayName("캐시 인프라가 예기치 못한 예외를 던지면")
	class WhenCacheInfrastructureFails {

		@Test
		@DisplayName("커밋은 성공하고 호출자에게 예외가 새어나가지 않는다")
		void keepsCommitSuccessfulWithoutLeakingException() {
			willThrow(new QueryTimeoutException("redis down"))
				 .given(cacheManager).getCache(CachePolicy.Name.USER);

			assertThatNoException()
				 .as("무효화 실패는 이미 커밋된 트랜잭션을 되돌릴 수 없다. 예외를 밖으로 내면 호출자가 롤백으로 오해한다")
				 .isThrownBy(() -> transactionTemplate.executeWithoutResult(status ->
					  userCommandService.changeEmail(userId, CHANGED_EMAIL)));
		}

		@Test
		@DisplayName("DB 변경은 그대로 커밋되어 있다")
		void persistsDatabaseChange() {
			willThrow(new QueryTimeoutException("redis down"))
				 .given(cacheManager).getCache(CachePolicy.Name.USER);

			try {
				transactionTemplate.executeWithoutResult(status ->
					 userCommandService.changeEmail(userId, CHANGED_EMAIL));
			} catch (RuntimeException ignored) {
				// 결함이 남아 있는 동안에도 DB 상태를 확인하기 위해 통과시킨다
			}

			reset(cacheManager);
			assertThat(userQueryService.findById(userId).email())
				 .as("커밋은 물리적으로 끝난 뒤에 무효화가 실행되므로 DB 는 영향받지 않는다")
				 .isEqualTo(CHANGED_EMAIL);
		}
	}

	private String cachedTitle() {
		ArticleView cached = cacheManager.getCache(CachePolicy.Name.ARTICLE)
			 .get(articleId, ArticleView.class);
		return cached == null ? null : cached.title();
	}
}
