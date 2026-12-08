package com.yakim.middleware.resilio.example.webflux;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * WebFlux 接入样例。
 * <p>
 * 与 MVC 的关键差别：WebFilter 阶段拿不到处理器注解，因此资源键只能来自路由模板
 * （{@code resilio.spring.reactive.route-resources}）。写 {@code @Governed} 在这里不会生效。
 */
@SpringBootApplication
public class ExampleSpringWebfluxApplication {

    public static void main(String[] args) {
        SpringApplication.run(ExampleSpringWebfluxApplication.class, args);
    }
}
