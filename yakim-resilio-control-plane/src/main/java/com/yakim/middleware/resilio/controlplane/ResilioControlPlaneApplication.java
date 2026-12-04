package com.yakim.middleware.resilio.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 控制面启动入口；当前仅基础装配，未开放治理写接口。 */
@SpringBootApplication
public class ResilioControlPlaneApplication {
    public static void main(String[] args) {
        SpringApplication.run(ResilioControlPlaneApplication.class, args);
    }
}
