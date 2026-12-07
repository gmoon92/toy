package com.gmoon.versionedcache.cache;

/**
 * 바뀌면 캐시 버전을 올려야 하는 엔티티. 자신이 어느 묶음의 버전에 속하는지 밝힌다.
 * <p>
 * 엔티티는 버전을 올리지 않는다. {@link CacheVersionListener} 가 엔티티 변경을 받아 커밋 후에 올린다.
 */
public interface Versioned {

	VersionKey versionKey();
}
