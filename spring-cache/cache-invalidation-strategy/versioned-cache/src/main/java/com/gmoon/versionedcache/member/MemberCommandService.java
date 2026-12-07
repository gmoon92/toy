package com.gmoon.versionedcache.member;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

@Transactional
@Service
@RequiredArgsConstructor
public class MemberCommandService {

	private final MemberRepository memberRepository;

	public Long join(Long teamId, String username) {
		return memberRepository.save(Member.of(teamId, username)).getId();
	}
}
