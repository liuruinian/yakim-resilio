package com.yakim.middleware.resilio.controlplane.adapter;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 管理台静态页入口。
 * <p>
 * Spring 的 welcome page 只对根路径生效，子目录不会自动回落到 index.html，
 * 所以 {@code /console/} 会 404——而那是用户唯一会手敲的地址。
 * 这里用 forward 而不是 redirect，保持地址栏不跳转。
 */
@Controller
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleWebController {

    @GetMapping({"/console", "/console/"})
    public String index() {
        return "forward:/console/index.html";
    }
}
