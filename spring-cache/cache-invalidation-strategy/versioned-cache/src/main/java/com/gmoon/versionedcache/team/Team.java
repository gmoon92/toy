package com.gmoon.versionedcache.team;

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
@Table(name = "teams")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
public class Team implements Versioned {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(nullable = false, unique = true)
	private String name;

	@Column(nullable = false)
	private String plan;

	private Team(String name, String plan) {
		this.name = name;
		this.plan = plan;
	}

	public static Team of(String name, String plan) {
		return new Team(name, plan);
	}

	public void changePlan(String plan) {
		this.plan = plan;
	}

	/**
	 * 팀 플랜은 그 팀 멤버의 캐시 값에 들어간다. 팀이 바뀌면 팀 묶음의 버전을 올려 멤버 캐시를 한꺼번에 버린다.
	 */
	@Override
	public VersionKey versionKey() {
		return VersionKey.of(VersionGroup.TEAM, id);
	}
}
