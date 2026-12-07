package com.gmoon.versionedcache.config;

/**
 * 캐시 버전을 함께 올리는 묶음을 전부 여기에 선언한다.
 * <p>
 * 버전 하나가 그 묶음에 속한 캐시 키 전부를 버린다. 묶음 이름은 Redis 의 버전 키와 캐시 키에 들어간다.
 */
public enum VersionGroup {

	TEAM("team");

	private final String keyName;

	VersionGroup(String keyName) {
		this.keyName = keyName;
	}

	public String keyName() {
		return keyName;
	}
}
