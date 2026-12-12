package dev.blindtalk;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * H2 演示数据库下的业务契约入口，运行共享读缓存及业务测试链。
 * 关闭自动后台扫描，由契约控制执行时机，不调用真实模型。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:training;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "blind.worker-enabled=false",
      "blind.circuit.open-duration-ms=3000"
    })
@ActiveProfiles("demo")
class DemoTrainingTest extends ResilienceAndCacheContract {}
