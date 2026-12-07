package com.gmoon.versionedcache.cache;

import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.SoftAssertions.*;
import static org.mockito.BDDMockito.*;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;

import com.gmoon.cacheinvalidation.test.IntegrationTest;
import com.gmoon.cacheinvalidation.test.SeparateTransaction;
import com.gmoon.cacheinvalidation.test.measure.DatabaseQueryCounter;
import com.gmoon.versionedcache.config.CachePolicy;
import com.gmoon.versionedcache.config.VersionGroup;
import com.gmoon.versionedcache.member.MemberCommandService;
import com.gmoon.versionedcache.member.MemberQueryService;
import com.gmoon.versionedcache.member.MemberView;
import com.gmoon.versionedcache.team.Team;
import com.gmoon.versionedcache.team.TeamCommandService;
import com.gmoon.versionedcache.team.TeamRepository;

@IntegrationTest
@DisplayName("데이터 버전으로 하는 무효화")
class CacheVersionTest {

	private static final String ORIGINAL_PLAN = "basic";
	private static final String CHANGED_PLAN = "premium";
	private static final int MEMBERS_IN_TEAM = 3;
	private static final long WAIT_SECONDS = 5;

	@Autowired TeamCommandService teamCommandService;
	@Autowired MemberCommandService memberCommandService;
	@Autowired MemberQueryService memberQueryService;
	@Autowired TeamRepository teamRepository;
	@Autowired CacheVersions cacheVersions;
	@Autowired TransactionTemplate transactionTemplate;
	@Autowired EntityManager entityManager;
	@Autowired ApplicationEventPublisher eventPublisher;
	@Autowired DatabaseQueryCounter databaseQueryCounter;
	@MockitoSpyBean CacheManager cacheManager;
	@MockitoSpyBean StringRedisTemplate redisTemplate;

	private Long teamId;
	private List<Long> memberIds;
	private Long otherTeamId;
	private Long otherTeamMemberId;

	@BeforeEach
	void setUp() {
		cacheManager.getCache(CachePolicy.Name.MEMBER).clear();
		cacheManager.getCache(CachePolicy.Name.MEMBER_PAGE).clear();
		long suffix = System.nanoTime();
		teamId = teamCommandService.register("team-" + suffix, ORIGINAL_PLAN);
		memberIds = IntStream.range(0, MEMBERS_IN_TEAM)
			 .mapToObj(i -> memberCommandService.join(teamId, "member-" + suffix + "-" + i))
			 .toList();
		otherTeamId = teamCommandService.register("other-team-" + suffix, ORIGINAL_PLAN);
		otherTeamMemberId = memberCommandService.join(otherTeamId, "other-member-" + suffix);
	}

	@Nested
	@DisplayName("팀 플랜을 바꾸면")
	class WhenPlanChanged {

		@Test
		@DisplayName("쓰기 서비스에 캐시 코드가 없어도 그 팀 멤버 모두가 새 플랜을 본다")
		void everyMemberSeesNewPlan() {
			readAllMembers();

			teamCommandService.changePlan(teamId, CHANGED_PLAN);

			assertThat(memberIds)
				 .as("팀 엔티티가 바뀐 사실에서 버전 올리기가 나온다. 버전 하나가 그 팀 멤버 키를 한꺼번에 바꾼다")
				 .allSatisfy(memberId -> assertThat(planSeenBy(memberId)).isEqualTo(CHANGED_PLAN));
		}

		@Test
		@DisplayName("캐시를 하나도 지우지 않는다")
		void deletesNothing() {
			readAllMembers();
			long deletesBefore = cacheDeletes(CachePolicy.Name.MEMBER);

			teamCommandService.changePlan(teamId, CHANGED_PLAN);

			assertThat(cacheDeletes(CachePolicy.Name.MEMBER))
				 .as("멤버가 몇 명이든 무효화 비용은 버전 INCR 한 번이다")
				 .isEqualTo(deletesBefore);
		}

		@Test
		@DisplayName("옛 버전 키는 지워지지 않고 TTL 까지 남는다")
		void leavesOldVersionKeysUntilTtl() {
			Long memberId = memberIds.get(0);
			memberQueryService.findMember(teamId, memberId);
			String oldKey = memberKey(memberId);

			teamCommandService.changePlan(teamId, CHANGED_PLAN);

			assertThat(memberCache().get(oldKey, MemberView.class))
				 .as("아무도 찾지 않을 뿐 메모리는 차지한다. 옛 키와 새 키가 TTL 동안 함께 있다")
				 .isNotNull()
				 .extracting(MemberView::teamPlan)
				 .isEqualTo(ORIGINAL_PLAN);
		}

		@Test
		@DisplayName("다른 팀의 캐시는 그대로 쓴다")
		void keepsOtherTeamCache() {
			memberQueryService.findMember(otherTeamId, otherTeamMemberId);

			teamCommandService.changePlan(teamId, CHANGED_PLAN);
			databaseQueryCounter.reset();
			memberQueryService.findMember(otherTeamId, otherTeamMemberId);

			assertThat(databaseQueryCounter.executedStatementCount())
				 .as("버전은 팀마다 따로다. 다른 팀 키는 바뀌지 않아 캐시가 응답한다")
				 .isZero();
		}
	}

	@Nested
	@DisplayName("바깥 트랜잭션이 아직 커밋되지 않았으면")
	class WhenOuterTransactionStillOpen {

		@Test
		@DisplayName("버전을 올리지 않는다")
		void keepsVersionUntilCommit() {
			long versionBefore = teamVersion();

			transactionTemplate.executeWithoutResult(status -> {
				teamCommandService.changePlan(teamId, CHANGED_PLAN);
				entityManager.flush();

				assertThat(teamVersion())
					 .as("엔티티 이벤트는 flush 때 오지만, 아직 커밋되지 않은 변경으로 키를 바꾸면 옛 값이 새 키에 적재될 수 있다")
					 .isEqualTo(versionBefore);
			});

			assertThat(teamVersion())
				 .as("커밋이 확정된 뒤에 오른다")
				 .isGreaterThan(versionBefore);
		}
	}

	@Nested
	@DisplayName("바깥 트랜잭션이 롤백되면")
	class WhenOuterTransactionRolledBack {

		@Test
		@DisplayName("버전을 올리지 않아 캐시를 그대로 쓴다")
		void keepsVersionOnRollback() {
			Long memberId = memberIds.get(0);
			memberQueryService.findMember(teamId, memberId);
			long versionBefore = teamVersion();

			transactionTemplate.executeWithoutResult(status -> {
				teamCommandService.changePlan(teamId, CHANGED_PLAN);
				entityManager.flush();
				status.setRollbackOnly();
			});

			assertSoftly(softly -> {
				softly.assertThat(teamVersion())
					 .as("flush 로 엔티티 이벤트가 왔어도 롤백이면 올리지 않는다")
					 .isEqualTo(versionBefore);
				softly.assertThat(planSeenBy(memberId))
					 .isEqualTo(ORIGINAL_PLAN);
			});
		}
	}

	@Nested
	@DisplayName("커밋 전에 옛 값을 읽은 조회가 버전이 오른 뒤에 적재하면")
	class WhenStaleReadLandsAfterVersionIncrease {

		private final CountDownLatch readerHoldingStaleValue = new CountDownLatch(1);
		private final CountDownLatch writerCommitted = new CountDownLatch(1);

		@Test
		@DisplayName("옛 값은 버려진 옛 버전 키에 들어가 보이지 않는다")
		void storesStaleValueUnderAbandonedKey() throws Exception {
			Long memberId = memberIds.get(0);
			holdCachePutUntilWriterCommits();

			CompletableFuture<MemberView> reader = CompletableFuture.supplyAsync(
				 () -> memberQueryService.findMember(teamId, memberId));
			assertThat(readerHoldingStaleValue.await(WAIT_SECONDS, TimeUnit.SECONDS))
				 .as("조회가 DB 에서 옛 값을 읽고 캐시에 넣기 직전에 멈춰야 한다")
				 .isTrue();

			teamCommandService.changePlan(teamId, CHANGED_PLAN);
			writerCommitted.countDown();
			MemberView readBeforeCommit = reader.get(WAIT_SECONDS, TimeUnit.SECONDS);

			assertSoftly(softly -> {
				softly.assertThat(readBeforeCommit.teamPlan())
					 .as("그 조회는 커밋 전의 옛 플랜을 읽었다")
					 .isEqualTo(ORIGINAL_PLAN);
				softly.assertThat(planSeenBy(memberId))
					 .as("키는 DB 를 읽기 전에 정해졌으므로 옛 값은 옛 버전 키에 들어갔다. "
						  + "같은 순서에서 DEL 은 옛 값을 남긴다 (write-invalidate)")
					 .isEqualTo(CHANGED_PLAN);
			});
		}

		/**
		 * 조회가 DB 를 읽은 뒤 캐시에 넣기 직전에 멈추게 한다.
		 * <p>
		 * {@code @Cacheable} 은 MISS 면 메서드를 실행한 뒤 {@code put} 한다.
		 * 그래서 {@code put} 에서 멈추면 옛 값을 읽었지만 아직 적재하지 않은 상태가 된다.
		 */
		private void holdCachePutUntilWriterCommits() {
			Cache memberCache = spy(memberCache());
			willAnswer(invocation -> {
				readerHoldingStaleValue.countDown();
				writerCommitted.await(WAIT_SECONDS, TimeUnit.SECONDS);
				return invocation.callRealMethod();
			}).given(memberCache).put(any(), any());
			willReturn(memberCache).given(cacheManager).getCache(CachePolicy.Name.MEMBER);
		}
	}

	@Nested
	@DisplayName("팀 멤버 목록(페이지별) 캐시는")
	class WhenMemberPagesCached {

		private static final int PAGE_SIZE = 2;

		@Test
		@DisplayName("멤버가 들어오면 어느 페이지가 캐시됐든 키를 지우지 않고 한 번에 새로 읽힌다")
		void refreshesEveryPageWhenMemberJoins() {
			memberQueryService.findMembers(teamId, 0, PAGE_SIZE);
			memberQueryService.findMembers(teamId, 1, PAGE_SIZE);
			long deletesBefore = cacheDeletes(CachePolicy.Name.MEMBER_PAGE);

			Long newcomerId = memberCommandService.join(teamId, "newcomer-" + System.nanoTime());

			assertSoftly(softly -> {
				softly.assertThat(memberQueryService.findMembers(teamId, 1, PAGE_SIZE).members())
					 .as("페이지·크기 조합마다 키가 따로라 지울 키를 셀 수 없지만, 팀 버전 하나가 모두 버린다")
					 .extracting(MemberView::memberId)
					 .contains(newcomerId);
				softly.assertThat(cacheDeletes(CachePolicy.Name.MEMBER_PAGE))
					 .as("목록 캐시를 하나도 지우지 않았다")
					 .isEqualTo(deletesBefore);
			});
		}

		@Test
		@DisplayName("팀 플랜이 바뀌면 목록 캐시도 함께 버려진다")
		void refreshesPagesWhenPlanChanges() {
			memberQueryService.findMembers(teamId, 0, PAGE_SIZE);

			teamCommandService.changePlan(teamId, CHANGED_PLAN);

			assertThat(memberQueryService.findMembers(teamId, 0, PAGE_SIZE).members())
				 .as("단건 캐시와 목록 캐시가 같은 팀 버전을 쓰므로 함께 버려진다")
				 .extracting(MemberView::teamPlan)
				 .containsOnly(CHANGED_PLAN);
		}

		@Test
		@DisplayName("멤버 한 명이 들어와도 그 팀의 다른 멤버 단건 캐시까지 버려진다")
		void alsoDiscardsUnchangedMemberCaches() {
			Long unchangedMemberId = memberIds.get(0);
			memberQueryService.findMember(teamId, unchangedMemberId);

			memberCommandService.join(teamId, "newcomer-" + System.nanoTime());
			databaseQueryCounter.reset();
			memberQueryService.findMember(teamId, unchangedMemberId);

			assertThat(databaseQueryCounter.executedStatementCount())
				 .as("묶음이 팀 전체라 바뀌지 않은 멤버의 캐시도 MISS 가 된다. 묶음을 크게 잡을수록 불필요한 DB 조회가 는다")
				 .isPositive();
		}
	}

	@Nested
	@DisplayName("버전을 커밋 전에 올리면")
	class WhenVersionIncreasedBeforeCommit {

		@Test
		@DisplayName("옛 값이 새 버전 키에 적재되어 TTL 까지 남는다")
		void storesStaleValueUnderNewKey() {
			Long memberId = memberIds.get(0);

			transactionTemplate.executeWithoutResult(status -> {
				bulkUpdatePlan(CHANGED_PLAN);
				cacheVersions.increase(teamVersionKey());

				SeparateTransaction.read(() -> memberQueryService.findMember(teamId, memberId));
			});

			assertSoftly(softly -> {
				softly.assertThat(cachedPlanUnderCurrentVersion(memberId))
					 .as("새 키가 이미 열렸는데 DB 는 아직 커밋 전이라, 끼어든 조회가 새 버전 키에 옛 플랜을 심는다")
					 .isEqualTo(ORIGINAL_PLAN);
				softly.assertThat(planSeenBy(memberId))
					 .as("커밋 전에 지우는 write-invalidate 의 실패가 그대로 돌아온다")
					 .isEqualTo(ORIGINAL_PLAN);
			});
		}
	}

	@Nested
	@DisplayName("벌크 UPDATE 로 플랜을 바꾸면")
	class WhenChangedByBulkUpdate {

		@Test
		@DisplayName("엔티티 이벤트가 없어 버전이 오르지 않고 옛 값이 남는다")
		void leavesStaleValueWithoutEntityEvent() {
			Long memberId = memberIds.get(0);
			memberQueryService.findMember(teamId, memberId);
			long versionBefore = teamVersion();

			transactionTemplate.executeWithoutResult(status -> bulkUpdatePlan(CHANGED_PLAN));

			assertSoftly(softly -> {
				softly.assertThat(teamRepository.findById(teamId).map(Team::getPlan))
					 .as("벌크 UPDATE 자체는 커밋된다")
					 .hasValue(CHANGED_PLAN);
				softly.assertThat(teamVersion())
					 .as("영속성 컨텍스트를 거치지 않아 하이버네이트가 엔티티 이벤트를 만들지 않는다")
					 .isEqualTo(versionBefore);
				softly.assertThat(planSeenBy(memberId))
					 .isEqualTo(ORIGINAL_PLAN);
			});
		}

		@Test
		@DisplayName("바뀐 팀을 발행하면 같은 경로로 버전이 올라 새 플랜을 본다")
		void increasesVersionWhenPublished() {
			Long memberId = memberIds.get(0);
			memberQueryService.findMember(teamId, memberId);

			transactionTemplate.executeWithoutResult(status -> {
				bulkUpdatePlan(CHANGED_PLAN);
				eventPublisher.publishEvent(teamRepository.findById(teamId).orElseThrow());
			});

			assertThat(planSeenBy(memberId))
				 .as("JPA 를 거치지 않는 쓰기는 엔티티를 발행해 알린다. 리스너가 같은 방식으로 커밋 후에 버전을 올린다")
				 .isEqualTo(CHANGED_PLAN);
		}
	}

	@Nested
	@DisplayName("버전을 올리지 못하면")
	class WhenVersionIncreaseFails {

		@Test
		@DisplayName("커밋은 성공하지만 옛 값이 TTL 까지 남는다")
		void keepsStaleValueSilently() {
			Long memberId = memberIds.get(0);
			memberQueryService.findMember(teamId, memberId);
			ValueOperations<String, String> failingIncrement = spy(redisTemplate.opsForValue());
			willThrow(new QueryTimeoutException("redis down")).given(failingIncrement).increment(anyString());
			willReturn(failingIncrement).given(redisTemplate).opsForValue();

			assertThatNoException()
				 .as("이미 커밋한 호출자에게 예외를 내면 롤백으로 오해한다")
				 .isThrownBy(() -> teamCommandService.changePlan(teamId, CHANGED_PLAN));

			reset(redisTemplate);
			assertSoftly(softly -> {
				softly.assertThat(teamRepository.findById(teamId).map(Team::getPlan))
					 .as("DB 변경은 커밋됐다")
					 .hasValue(CHANGED_PLAN);
				softly.assertThat(cachedPlanUnderCurrentVersion(memberId))
					 .as("버전 INCR 유실은 DEL 유실과 같다. 키가 그대로라 옛 값을 계속 읽는다. 복구하려면 outbox 처럼 지시를 DB 에 남겨야 한다")
					 .isEqualTo(ORIGINAL_PLAN);
			});
		}
	}

	@Nested
	@DisplayName("버전을 읽지 못하면")
	class WhenVersionUnreadable {

		@Test
		@DisplayName("조회 자체가 실패한다")
		void failsToRead() {
			ValueOperations<String, String> failingRead = spy(redisTemplate.opsForValue());
			willThrow(new QueryTimeoutException("redis down")).given(failingRead).get(anyString());
			willReturn(failingRead).given(redisTemplate).opsForValue();

			assertThatThrownBy(() -> memberQueryService.findMember(teamId, memberIds.get(0)))
				 .as("캐시 오류 처리기는 캐시 조회·적재만 감싸고 키 생성은 감싸지 않는다. "
					  + "다른 모듈은 Redis 가 죽어도 DB 로 넘어가지만, 키에 버전을 넣으면 Redis 장애가 조회 장애가 된다")
				 .hasStackTraceContaining("redis down");
		}
	}

	private void readAllMembers() {
		memberIds.forEach(memberId -> memberQueryService.findMember(teamId, memberId));
	}

	private String planSeenBy(Long memberId) {
		return memberQueryService.findMember(teamId, memberId).teamPlan();
	}

	private String cachedPlanUnderCurrentVersion(Long memberId) {
		MemberView cached = memberCache().get(memberKey(memberId), MemberView.class);
		return cached == null ? null : cached.teamPlan();
	}

	/**
	 * 키 생성기가 만들어야 할 키. 키 생성기로 만들면 생성기가 틀려도 기대값이 함께 틀려 테스트가 알아채지 못한다.
	 */
	private String memberKey(Long memberId) {
		return "team:%d:v%d:%d".formatted(teamId, teamVersion(), memberId);
	}

	private long teamVersion() {
		return cacheVersions.current(teamVersionKey());
	}

	private VersionKey teamVersionKey() {
		return VersionKey.of(VersionGroup.TEAM, teamId);
	}

	private void bulkUpdatePlan(String plan) {
		entityManager.createQuery("update Team t set t.plan = :plan where t.id = :id")
			 .setParameter("plan", plan)
			 .setParameter("id", teamId)
			 .executeUpdate();
	}

	private long cacheDeletes(String cacheName) {
		return ((RedisCache)cacheManager.getCache(cacheName)).getStatistics().getDeletes();
	}

	private Cache memberCache() {
		return cacheManager.getCache(CachePolicy.Name.MEMBER);
	}
}
