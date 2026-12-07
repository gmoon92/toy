package com.gmoon.versionedcache.cache;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.gmoon.versionedcache.config.JpaEntityEventListener;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 엔티티가 바뀌었다는 신호를 받아, {@link Versioned} 이면 그 묶음의 버전을 커밋 후에 올린다.
 * <p>
 * 신호원은 둘이다. 영속성 컨텍스트를 거친 변경은 하이버네이트 엔티티 이벤트로 받고,
 * JPA 를 거치지 않은 쓰기(벌크 연산 등)는 직접 발행한 엔티티로 받는다. 벌크 연산은 발행하지 않으면 버전도 오르지 않는다.
 * <p>
 * 커밋 전에 올리면 그사이 옛 값을 읽은 조회가 새 버전 키에 옛 값을 적재한다. 그래서 신호가 커밋 전에 와도 올리는 것은 커밋 후다.
 * 한 트랜잭션에서 같은 묶음을 여러 번 알리면 버전도 여러 번 오른다. 키가 바뀐다는 결과는 같으므로 걸러내지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CacheVersionListener extends JpaEntityEventListener<Versioned> {

	private final CacheVersions cacheVersions;

	/**
	 * 신호는 flush 중이거나 커밋 직전, 즉 트랜잭션 안에서 온다. 여기서 예외가 새면 캐시 때문에 트랜잭션이 롤백되므로 삼킨다.
	 */
	@Override
	@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
	public void onEntityChanged(Versioned entity) {
		try {
			increaseAfterCommit(entity.versionKey());
		} catch (RuntimeException e) {
			log.warn("Failed to schedule cache version increase. The caller's transaction is not affected.", e);
		}
	}

	private void increaseAfterCommit(VersionKey versionKey) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			increaseQuietly(versionKey);
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

			/**
			 * {@code afterCommit()} 이 아니라 {@code afterCompletion()} 에서 올린다.
			 * {@code afterCommit()} 의 예외는 이미 커밋한 호출자에게 전파되어 롤백으로 오해하게 만든다
			 * (spring-tx {@code TransactionSynchronizationUtils#invokeAfterCommit}).
			 */
			@Override
			public void afterCompletion(int status) {
				if (status == STATUS_COMMITTED) {
					increaseQuietly(versionKey);
				}
			}
		});
	}

	private void increaseQuietly(VersionKey versionKey) {
		try {
			cacheVersions.increase(versionKey);
		} catch (RuntimeException e) {
			log.error("Failed to increase cache version of {}. Its caches stay until TTL.", versionKey.value(), e);
		}
	}
}
