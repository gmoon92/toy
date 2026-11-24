package com.gmoon.cacheinvalidation.test;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 컨테이너는 테스트 JVM 하나에서 한 번만 띄우고 스프링 컨텍스트들이 나눠 쓴다.
 * <p>
 * 그래서 컨텍스트가 닫힐 때 컨테이너를 멈추면 안 된다. Spring Boot 의
 * {@code TestcontainersLifecycleBeanPostProcessor} 는 컨텍스트가 닫힐 때 컨테이너 빈의 {@code close()} 를 부르고
 * (reuse 를 실제로 켠 경우만 예외), 그러면 아직 열려 있는 다른 컨텍스트의 연결이 끊긴다.
 * 컨텍스트 설정이 다른 테스트가 둘 이상이면 JVM 종료 때 컨텍스트가 하나씩 닫히며 이 일이 생긴다.
 * 그래서 {@code stop()} 을 비운 컨테이너를 쓴다. 정리는 Testcontainers 의 Ryuk 가 JVM 이 끝난 뒤에 맡는다.
 */
public final class Containers {

	private static final DockerImageName MYSQL_IMAGE = DockerImageName.parse("mysql:8.4.4");
	private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7-alpine");
	private static final int REDIS_PORT = 6379;
	private static final boolean REUSABLE = System.getenv("CI") == null;

	private static final MySQLContainer<?> MYSQL = new JvmScopedMySql(MYSQL_IMAGE)
		 .withDatabaseName("cache_invalidation")
		 .withReuse(REUSABLE);

	private static final GenericContainer<?> REDIS = new JvmScopedGeneric(REDIS_IMAGE)
		 .withExposedPorts(REDIS_PORT)
		 .withReuse(REUSABLE);

	static {
		MYSQL.start();
		REDIS.start();
	}

	private Containers() {
	}

	public static MySQLContainer<?> mysql() {
		return MYSQL;
	}

	public static GenericContainer<?> redis() {
		return REDIS;
	}

	private static final class JvmScopedMySql extends MySQLContainer<JvmScopedMySql> {

		private JvmScopedMySql(DockerImageName image) {
			super(image);
		}

		@Override
		public void stop() {
			// 위 클래스 주석 참고: 컨텍스트가 닫힐 때 공유 컨테이너를 멈추지 않는다
		}
	}

	private static final class JvmScopedGeneric extends GenericContainer<JvmScopedGeneric> {

		private JvmScopedGeneric(DockerImageName image) {
			super(image);
		}

		@Override
		public void stop() {
			// 위 클래스 주석 참고: 컨텍스트가 닫힐 때 공유 컨테이너를 멈추지 않는다
		}
	}
}
