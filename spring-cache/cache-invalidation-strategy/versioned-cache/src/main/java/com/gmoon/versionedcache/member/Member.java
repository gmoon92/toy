package com.gmoon.versionedcache.member;

import com.gmoon.versionedcache.cache.VersionKey;
import com.gmoon.versionedcache.cache.Versioned;
import com.gmoon.versionedcache.config.VersionGroup;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "members")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
public class Member implements Versioned {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(nullable = false)
	private Long teamId;

	@Column(nullable = false, unique = true)
	private String username;

	private Member(Long teamId, String username) {
		this.teamId = teamId;
		this.username = username;
	}

	public static Member of(Long teamId, String username) {
		return new Member(teamId, username);
	}

	/**
	 * 멤버가 들어오고 나가면 팀의 멤버 목록이 바뀐다. 그래서 멤버도 팀 묶음에 속한다.
	 * 대가로 멤버 한 명이 바뀌어도 그 팀의 멤버 캐시가 모두 버려진다(묶음이 클 때의 비용).
	 */
	@Override
	public VersionKey versionKey() {
		return VersionKey.of(VersionGroup.TEAM, teamId);
	}
}
