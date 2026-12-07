package com.gmoon.versionedcache.member;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;

import org.springframework.data.jpa.repository.JpaRepository;

public interface MemberRepository extends JpaRepository<Member, Long> {

	Optional<Member> findByIdAndTeamId(Long id, Long teamId);

	List<Member> findByTeamIdOrderByIdAsc(Long teamId, Pageable pageable);
}
