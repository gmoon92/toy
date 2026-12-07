package com.gmoon.eventdriveninvalidate.user;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gmoon.eventdriveninvalidate.config.CacheConfig;
import com.gmoon.eventdriveninvalidate.config.CachePolicy;

import lombok.RequiredArgsConstructor;

/**
 * 로컬 캐시는 값을 직렬화하지 않고 객체 그대로 둔다. 호출자가 고치면 같은 서버의 다른 조회도 고친 값을 보므로
 * 불변 객체({@link UserView})만 캐시한다.
 */
@Transactional(readOnly = true)
@Service
@RequiredArgsConstructor
public class UserQueryService {

	private final UserRepository userRepository;

	@Cacheable(cacheNames = CachePolicy.Name.USER, keyGenerator = CacheConfig.STRING_KEY)
	public UserView findById(Long id) {
		return userRepository.findById(id)
			 .map(UserView::from)
			 .orElse(null);
	}
}
