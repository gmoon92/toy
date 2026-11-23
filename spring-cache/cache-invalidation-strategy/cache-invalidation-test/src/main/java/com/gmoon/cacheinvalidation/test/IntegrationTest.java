package com.gmoon.cacheinvalidation.test;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import com.gmoon.cacheinvalidation.test.measure.MeasureConfig;

/**
 * 데이터소스 출처만 프로파일로 갈아끼운다.
 * <ul>
 *     <li>기본: {@code application-test.yml} 의 공유 DB 서버 + 모듈별 스키마 (다른 모듈과 동일)</li>
 *     <li>{@code -Ptestcontainers}: 컨테이너를 띄워 접속 정보를 덮어씀</li>
 * </ul>
 * 스키마명, data.sql 은 두 경로에서 동일하다.
 * ddl-auto 만 다르다. 컨테이너 경로는 {@code application-testcontainers.yml} 이 {@code create} 로 덮어
 * 종료 때 이미 정리된 DB 에 접속하지 않는다.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@SpringBootTest
@Import({ContainerConfig.class, MeasureConfig.class})
@ActiveProfiles(resolver = ProfileResolver.class)
public @interface IntegrationTest {
}
