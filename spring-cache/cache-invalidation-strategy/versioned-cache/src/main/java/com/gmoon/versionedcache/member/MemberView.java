package com.gmoon.versionedcache.member;

import com.gmoon.versionedcache.team.Team;

/**
 * 멤버와 그 팀의 플랜을 함께 담는다. 팀 플랜이 바뀌면 그 팀 멤버의 캐시 값이 모두 옛 값이 된다.
 */
public record MemberView(Long memberId, String username, Long teamId, String teamPlan) {

	public static MemberView of(Member member, Team team) {
		return new MemberView(member.getId(), member.getUsername(), team.getId(), team.getPlan());
	}
}
