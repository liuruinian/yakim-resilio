package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.ReleaseStore;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.Map;

/**
 * 短事务租约协调，投递网络调用不经过该事务。
 */
@Service
@Profile("local-integration")
public class OutboxCoordinator {
    private final ReleaseStore store;

    public OutboxCoordinator(ReleaseStore store) {
        this.store = store;
    }

    @Transactional
    public Map<String, Object> claim(String owner) {
        var task = store.claim(owner);
        if (task == null) return null;
        var copy = new HashMap<>(task);
        copy.put("owner", owner);
        return Map.copyOf(copy);
    }

    @Transactional
    public boolean renew(Map<String, Object> task) {
        return store.renew(task) == 1;
    }

    @Transactional
    public void finish(Map<String, Object> task, String result, String reason) {
        int attempts = ((Number) task.get("attempts")).intValue();
        String state = result.equals("RETRY") ? (attempts >= 10 ? "FAILED" : "PENDING") : result;
        var parameters = new HashMap<>(task);
        parameters.put("state", state);
        parameters.put("reason", reason);
        parameters.put("backoff", 1 << Math.min(attempts - 1, 4));
        if (store.finish(parameters) != 1) return;
        String delivery = switch (state) {
            case "DONE" -> "DELIVERED";
            case "FAILED" -> "FAILED";
            case "OBSOLETE" -> "OBSOLETE";
            default -> "PENDING";
        };
        store.delivery((String) task.get("releaseId"), delivery);
        store.audit(Map.of("appId", task.get("appId"), "actor", task.get("owner"), "action", "OUTBOX_" + state,
                "releaseId", task.get("releaseId"), "detail", reason));
    }
}
