package com.gmoon.versionedcache.cache;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.stream.Collectors;

import org.springframework.cache.interceptor.KeyGenerator;
import org.springframework.util.Assert;

import com.gmoon.versionedcache.config.VersionGroup;

/**
 * 메서드의 첫 인자를 묶음 id 로 보고, 그 묶음의 현재 버전을 넣어 캐시 키를 만든다.
 * 나머지 인자는 그 뒤에 {@code :} 로 잇는다. 예: {@code findMember(100, 1)} → {@code team:100:v17:1}.
 * <p>
 * 버전은 키를 만들 때 한 번만 읽는다. Spring 은 키를 메서드 실행 전에 만들고, 적재할 때 다시 만들지 않고 그 키를 쓴다
 * (spring-context 6.1.2+ {@code CacheAspectSupport.CacheOperationContext#getGeneratedKey}).
 * 그래서 버전은 DB 를 읽기 전에 정해지고, 그사이 버전이 오르면 이 조회가 읽은 옛 값은 이미 버려진 옛 버전 키에 들어간다.
 * <p>
 * 같은 일을 캐시 데코레이터({@code Cache#get}·{@code put} 마다 버전을 붙임)로 하면 안 된다.
 * {@code put} 시점에 버전을 다시 읽어, DB 를 읽은 뒤에 오른 새 버전 키에 옛 값을 넣는다.
 */
public class VersionedKeyGenerator implements KeyGenerator {

	private final VersionGroup group;
	private final CacheVersions cacheVersions;

	public VersionedKeyGenerator(VersionGroup group, CacheVersions cacheVersions) {
		this.group = group;
		this.cacheVersions = cacheVersions;
	}

	@Override
	public Object generate(Object target, Method method, Object... params) {
		Assert.isTrue(params.length >= 2, () -> "Versioned cache key needs the " + group.keyName()
			 + " id as the first argument and at least one more argument: " + method);
		VersionKey versionKey = VersionKey.of(group, params[0]);

		return "%s:v%s:%s".formatted(
			 versionKey.value(),
			 cacheVersions.current(versionKey),
			 Arrays.stream(params, 1, params.length)
				  .map(String::valueOf)
				  .collect(Collectors.joining(":"))
		);
	}
}
