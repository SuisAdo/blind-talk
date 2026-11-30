package dev.blindtalk;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 后端启动入口，加载 Spring Boot 应用与定时任务。
 * 区分训练服务和本机维护命令；维护模式关闭训练后台执行，避免评测或复核触发待处理训练。
 */
@SpringBootApplication
@EnableScheduling
public class Application {
  public static void main(String[] args) {
    var application=new SpringApplication(Application.class);
    application.addListeners(new org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent>() {
      @Override public void onApplicationEvent(org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent event) {
        var environment=event.getEnvironment();
        boolean quality=!environment.getProperty("blind.quality-command","").isBlank();
        boolean evaluation=!environment.getProperty("blind.evaluation-command","").isBlank()||environment.getProperty("blind.evaluate",Boolean.class,false);
        if(quality&&evaluation)throw new IllegalArgumentException("一次维护进程只执行一种命令");
        if(quality||evaluation)
          event.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("quality-maintenance",
              java.util.Map.of("blind.worker-enabled",false,"blind.mq-enabled",false,"blind.maintenance-mode",true)));
      }
    });
    var context=application.run(args);
    if(!context.getEnvironment().getProperty("blind.quality-command","").isBlank()
        ||!context.getEnvironment().getProperty("blind.evaluation-command","").isBlank()
        ||context.getEnvironment().getProperty("blind.evaluate",Boolean.class,false))SpringApplication.exit(context);
  }
}
