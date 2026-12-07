package com.gmoon.versionedcache.member;

import java.util.List;

/**
 * 팀 멤버 목록의 한 페이지. 목록 캐시 값이다.
 * <p>
 * 페이지·크기 조합마다 키가 하나씩 생기므로, 멤버가 바뀌었을 때 지울 키를 하나하나 셀 수 없다.
 * 버전 캐시가 쓸모 있는 전형적인 경우다.
 * <p>
 * {@code List} 를 그대로 캐시 값 타입으로 두면 원소가 {@code Map} 으로 돌아오므로 레코드로 감싼다.
 */
public record MemberPage(List<MemberView> members) {
}
