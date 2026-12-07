package com.gmoon.versionedcache.member;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gmoon.versionedcache.config.CacheConfig;
import com.gmoon.versionedcache.config.CachePolicy;
import com.gmoon.versionedcache.team.TeamRepository;

import lombok.RequiredArgsConstructor;

/**
 * 멤버 캐시 키에는 팀 버전이 들어간다({@link CacheConfig#TEAM_VERSIONED_KEY}). 키 생성기가 첫 인자를 팀 id 로 읽는다.
 */
@Transactional(readOnly = true)
@Service
@RequiredArgsConstructor
public class MemberQueryService {

	private final MemberRepository memberRepository;
	private final TeamRepository teamRepository;

	@Cacheable(cacheNames = CachePolicy.Name.MEMBER, keyGenerator = CacheConfig.TEAM_VERSIONED_KEY)
	public MemberView findMember(Long teamId, Long memberId) {
		return memberRepository.findByIdAndTeamId(memberId, teamId)
			 .flatMap(member -> teamRepository.findById(teamId).map(team -> MemberView.of(member, team)))
			 .orElse(null);
	}

	/**
	 * 팀 멤버 목록의 한 페이지. 키는 {@code team:{팀}:v{버전}:{페이지}:{크기}} 다.
	 * 페이지·크기 조합이 몇 개든, 팀 버전이 오르면 모두 함께 버려진다.
	 */
	@Cacheable(cacheNames = CachePolicy.Name.MEMBER_PAGE, keyGenerator = CacheConfig.TEAM_VERSIONED_KEY)
	public MemberPage findMembers(Long teamId, int page, int size) {
		return teamRepository.findById(teamId)
			 .map(team -> new MemberPage(memberRepository.findByTeamIdOrderByIdAsc(teamId, PageRequest.of(page, size)).stream()
				  .map(member -> MemberView.of(member, team))
				  .toList()))
			 .orElse(null);
	}
}
