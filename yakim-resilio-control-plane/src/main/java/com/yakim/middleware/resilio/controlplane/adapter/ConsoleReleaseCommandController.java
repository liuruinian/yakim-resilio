package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.yakim.middleware.resilio.controlplane.app.PublicationService;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 发布命令的内容哈希预览。
 * <p>
 * 审批闸门比对的是「内容哈希」而不是「意图」：批准时提交的哈希必须与发版时命令算出的哈希
 * 逐位相同。所以页面在提交审批前必须先拿到这个哈希——否则页面只能让用户手填，
 * 填错了就变成「批准 A、发布 B」。这里直接调用发布端同一个 {@link RuleCodec#write}
 * 计算，不另写一份序列化，避免两套口径。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleReleaseCommandController {

    @PostMapping("/console/api/releases/command-hash")
    @SaCheckPermission("release:read")
    public Map<String, Object> commandHash(@RequestBody PublicationService.Create command) {
        String hash = RuleCodec.sha256(RuleCodec.write(command));
        return Map.of("action", PublicationService.ACTION_CREATE, "commandHash", hash,
                "expectedRevision", command.expectedRevision());
    }
}
