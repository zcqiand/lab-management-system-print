package io.xr.harness;

import java.io.IOException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot 入口 + registry 装配（Task 8 接线）。
 *
 * <p>包名固定为 {@code io.xr.harness} 以与 harness 同栈共存。重命名为实际项目根包的推荐时机：在 {@code
 * docs/functions/function-tree.md} 已经能稳定支撑业务模块前，不必动。
 *
 * <p>registry bean：启动期 classpath 工厂装载（fat jar 无实 Path，R14 裁定）。装载失败 = 上下文启动失败（fail-fast，禁 env
 * 兜底）——启动红比渲染红好找根因。
 */
@SpringBootApplication
@Configuration
public class Application {

  public static void main(String[] args) {
    SpringApplication.run(Application.class, args);
  }

  /** 模板 registry：classpath 资产启动常驻（fail-fast：任一资产缺失/形状坏 = 启动失败）。 */
  @Bean
  TemplateRegistry templateRegistry() throws IOException {
    return TemplateRegistry.loadTemplatesFromClasspath();
  }
}
