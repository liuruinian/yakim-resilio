package com.yakim.middleware.resilio.controlplane.adapter;

import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestControllerAdvice
@Profile("local-integration")
public class LocalErrorHandler {
    @ExceptionHandler(CommandRejected.class)
    public ResponseEntity<?> rejected(CommandRejected failure) {
        int status = switch (failure.kind()) {
            case UNAUTHORIZED -> 401;
            case FORBIDDEN -> 403;
            case CONFLICT -> 409;
            case INVALID -> 422;
            case NOT_FOUND -> 404;
            case NOT_READY -> 503;
            case RATE_LIMITED -> 429;
        };
        return ResponseEntity.status(status).body(Map.of("reason", failure.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> invalid(IllegalArgumentException failure) {
        boolean tooLarge = failure instanceof RuleCodec.Rejected r && r.reason() == RuleCodec.Reason.TOO_LARGE;
        return ResponseEntity.status(tooLarge ? 413 : 422).body(Map.of("reason", tooLarge ? "TOO_LARGE" : "INVALID_REQUEST"));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<?> database(DataAccessException failure) {
        return ResponseEntity.status(503).body(Map.of("reason", "STORE_UNAVAILABLE"));
    }

    /**
     * Sa-Token 未登录/会话过期。不映射的话会变成 500，前端无法区分「会话过期」与「服务端故障」，
     * 排查时会往错误方向找。原因码保持稳定，不携带会话或令牌内容。
     */
    @ExceptionHandler(cn.dev33.satoken.exception.NotLoginException.class)
    public ResponseEntity<?> notLoggedIn(cn.dev33.satoken.exception.NotLoginException failure) {
        return ResponseEntity.status(401).body(Map.of("reason", "NOT_LOGGED_IN"));
    }

    /** Sa-Token 权限不足（@SaCheckPermission 未通过）。 */
    @ExceptionHandler(cn.dev33.satoken.exception.NotPermissionException.class)
    public ResponseEntity<?> notPermitted(cn.dev33.satoken.exception.NotPermissionException failure) {
        return ResponseEntity.status(403).body(Map.of("reason", "ROLE_REQUIRED"));
    }
}
