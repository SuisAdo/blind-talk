package dev.blindtalk;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Testcontainers 真实 MySQL 下的业务契约测试入口，运行与 H2 相同的契约链。
 * 需要 Docker；未提供 Docker 而跳过不能算真实 MySQL 验证通过。
 */
@SpringBootTest(properties = {"blind.worker-enabled=false", "blind.circuit.open-duration-ms=3000"})
@ActiveProfiles("demo")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class MySqlTrainingTest extends ResilienceAndCacheContract {
  @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
    properties.add("spring.datasource.username", MYSQL::getUsername);
    properties.add("spring.datasource.password", MYSQL::getPassword);
  }
  @org.junit.jupiter.api.AfterAll
  static void closeContextBeforeContainer(org.springframework.context.ConfigurableApplicationContext context) {
    // Keep the context active for Spring's after-class events; stop DB users before Docker exits.
    context.getBeansOfType(org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class).values()
        .forEach(org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor::destroy);
    context.getBeansOfType(com.zaxxer.hikari.HikariDataSource.class).values().forEach(com.zaxxer.hikari.HikariDataSource::close);
  }
}
