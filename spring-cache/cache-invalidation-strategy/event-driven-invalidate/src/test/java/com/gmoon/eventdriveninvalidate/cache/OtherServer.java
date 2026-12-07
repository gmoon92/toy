package com.gmoon.eventdriveninvalidate.cache;

import java.util.List;

import javax.sql.DataSource;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import com.gmoon.cacheinvalidation.test.Profiles;
import com.gmoon.eventdriveninvalidate.EventDrivenInvalidateApplication;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 같은 DB·Redis 를 쓰는 두 번째 서버.
 * <p>
 * 별도 스프링 컨텍스트라 로컬 캐시, 구독 연결, 캐시 관리자가 모두 첫 서버와 따로다.
 * 접속 정보는 첫 서버의 빈에서 읽는다. 컨테이너 경로에서는 접속 정보가 속성이 아니라 빈으로만 주어지기 때문이다.
 */
final class OtherServer implements AutoCloseable {

	/**
	 * 이 서버의 Redis 연결 이름. 구독 연결만 골라 끊을 때 {@code CLIENT LIST} 에서 이 이름으로 찾는다.
	 */
	static final String CLIENT_NAME = "event-driven-invalidate-test-other";

	private final ConfigurableApplicationContext context;

	private OtherServer(ConfigurableApplicationContext context) {
		this.context = context;
	}

	/**
	 * 접속 정보는 명령행 인자로 넘긴다. {@link SpringApplicationBuilder#properties} 는 기본 속성이라
	 * {@code application-test.yml} 에 덮인다.
	 * 스키마는 첫 서버가 만들었으므로 다시 만들지 않는다.
	 */
	static OtherServer startSharingWith(ApplicationContext first) throws Exception {
		HikariDataSource dataSource = first.getBean(DataSource.class).unwrap(HikariDataSource.class);
		LettuceConnectionFactory connectionFactory = first.getBean(LettuceConnectionFactory.class);
		List<String> args = List.of(
			 "--spring.datasource.url=" + dataSource.getJdbcUrl(),
			 "--spring.datasource.username=" + dataSource.getUsername(),
			 "--spring.datasource.password=" + dataSource.getPassword(),
			 "--spring.data.redis.host=" + connectionFactory.getHostName(),
			 "--spring.data.redis.port=" + connectionFactory.getPort(),
			 "--spring.data.redis.client-name=" + CLIENT_NAME,
			 "--spring.jpa.hibernate.ddl-auto=none",
			 "--spring.main.banner-mode=off"
		);
		ConfigurableApplicationContext context = new SpringApplicationBuilder(EventDrivenInvalidateApplication.class)
			 .web(WebApplicationType.NONE)
			 .profiles(Profiles.TEST)
			 .run(args.toArray(String[]::new));
		return new OtherServer(context);
	}

	<T> T bean(Class<T> type) {
		return context.getBean(type);
	}

	@Override
	public void close() {
		context.close();
	}
}
