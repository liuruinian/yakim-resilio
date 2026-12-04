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
}
