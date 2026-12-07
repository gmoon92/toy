package com.gmoon.versionedcache.cache;

import org.springframework.util.Assert;

import com.gmoon.versionedcache.config.VersionGroup;

/**
 * 버전 하나가 가리키는 묶음. 예: 팀 100 → {@code team:100}.
 */
public record VersionKey(VersionGroup group, Object id) {

	public VersionKey {
		Assert.notNull(group, "version group must not be null");
		Assert.notNull(id, "version group id must not be null");
	}

	public static VersionKey of(VersionGroup group, Object id) {
		return new VersionKey(group, id);
	}

	public String value() {
		return group.keyName() + ":" + id;
	}
}
