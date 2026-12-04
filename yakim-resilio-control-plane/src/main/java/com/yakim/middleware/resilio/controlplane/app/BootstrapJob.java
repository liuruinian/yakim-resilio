package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.*;

/**
 * 一次性初始化：worker 启动前运行，不允许重跑时覆盖已初始化发布流。
 */
@Component
@Profile("local-integration")
public class BootstrapJob implements ApplicationRunner {
    private final PublicationService publications;
    private final ReleaseStore store;
    private final ReleaseTransport transport;
    private final LocalIntegration settings;

    public BootstrapJob(PublicationService publications, ReleaseStore store, ReleaseTransport transport, LocalIntegration settings) {
        this.publications = publications;
        this.store = store;
        this.transport = transport;
        this.settings = settings;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (!settings.action().equals("bootstrap")) return;
        RuleDocument document;
        try (var stream = getClass().getResourceAsStream("/local-seed.json")) {
            if (stream == null) throw new IllegalStateException("缺少本地 seed 模板");
            document = RuleCodec.read(RuleCodec.utf8(stream.readNBytes(RuleCodec.MAX_BYTES + 1)), RuleDocument.class);
        }
        var release = publications.prepareSeed(document);
        String wire = (String) release.get("envelope");
        var expected = RuleCodec.verify(wire, SCOPE, settings.trustedKeys()).envelope();
        String remote = transport.read();
        if (remote == null) {
            if (Boolean.TRUE.equals(store.application(APP_ID).get("initialized"))) {
                throw new IllegalStateException("已初始化发布物流失配置，拒绝重新创建 seed");
            }
            transport.createSeed(wire);
        }
        // 服务端异步 dump 后读取确认，不依赖 SDK snapshot 回退。
        boolean verified = false;
        for (int attempt = 0; attempt < 20; attempt++) {
            remote = transport.read();
            if (remote != null) {
                var actual = RuleCodec.verify(remote, SCOPE, settings.trustedKeys()).envelope();
                if (actual.revision() != expected.revision() || !actual.checksum().equals(expected.checksum())) {
                    throw new IllegalStateException("现有发布物与 PG 不一致，禁止覆写");
                }
                verified = true;
                break;
            }
            Thread.sleep(250);
        }
        if (!verified) throw new IllegalStateException("seed 尚未在 Nacos 确认");
        publications.finishSeed((String) release.get("id"));
    }
}
