package com.yakim.middleware.resilio.example.mvc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring MVC 接入样例。
 * <p>
 * 默认 profile（local）不需要任何中间件：策略来自 application.yml 的 properties 源，
 * 直接 `mvn spring-boot:run` 即可观察到 200 / 429 / 503 三种结果。
 * 另有两个 profile 演示真实链路：`signed`（Nacos 签名快照）、`quota`（Redis 共享配额）。
 */
@SpringBootApplication
public class ExampleSpringMvcApplication {

    public static void main(String[] args) {
        SpringApplication.run(ExampleSpringMvcApplication.class, args);
    }
}
