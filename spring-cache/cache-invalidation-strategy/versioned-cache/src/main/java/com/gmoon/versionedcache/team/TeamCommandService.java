package com.gmoon.versionedcache.team;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

@Transactional
@Service
@RequiredArgsConstructor
public class TeamCommandService {

	private final TeamRepository teamRepository;

	public Long register(String name, String plan) {
		return teamRepository.save(Team.of(name, plan)).getId();
	}

	public void changePlan(Long teamId, String plan) {
		teamRepository.findById(teamId)
			 .orElseThrow(() -> new IllegalArgumentException("Team not found: " + teamId))
			 .changePlan(plan);
	}
}
