package sl.anbarrpay.coreapi.api;

import jakarta.validation.ConstraintViolationException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.server.ResponseStatusException;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;

@ControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        FieldError fieldError = ex.getBindingResult().getFieldError();
        String field = fieldError != null ? fieldError.getField() : null;
        String message = fieldError != null ? fieldError.getDefaultMessage() : "Validation failed";
        return problem(HttpStatus.BAD_REQUEST, "validation_error", message, field);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Map<String, Object>> handleConstraintViolation(ConstraintViolationException ex) {
        String message = ex.getConstraintViolations().stream()
            .findFirst()
            .map(v -> v.getMessage())
            .orElse("Validation failed");
        return problem(HttpStatus.BAD_REQUEST, "validation_error", message, null);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        return problem(HttpStatus.BAD_REQUEST, "invalid_request", ex.getMessage(), null);
    }

    @ExceptionHandler(AuthSessionStore.UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(AuthSessionStore.UnauthorizedException ex) {
        return problem(HttpStatus.UNAUTHORIZED, "unauthorized", ex.getMessage(), null);
    }

    // Rate limiting: 429 with the standard Retry-After header (docs/api.md §1).
    @ExceptionHandler(sl.anbarrpay.coreapi.auth.RateLimitedException.class)
    public ResponseEntity<Map<String, Object>> handleRateLimited(sl.anbarrpay.coreapi.auth.RateLimitedException ex) {
        String requestId = UUID.randomUUID().toString();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header("Retry-After", Long.toString(ex.retryAfterSeconds()))
            .body(ApiErrorBody.from("rate_limited", ex.getMessage(), requestId, null).toMap());
    }

    // Illegal state-machine transitions are server faults — the API never
    // accepts a transition the contract forbids; clients see 409.
    @ExceptionHandler(sl.anbarrpay.coreapi.transaction.TransactionState.IllegalTransitionException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalTransition(
            sl.anbarrpay.coreapi.transaction.TransactionState.IllegalTransitionException ex) {
        return problem(HttpStatus.CONFLICT, "invalid_state", "The transaction cannot move to that state.", null);
    }

    // Refusal to invent financial state when the ledger is unreachable: the
    // caller should retry; nothing was mutated. 503, never a fabricated 200.
    @ExceptionHandler(sl.anbarrpay.coreapi.ledger.LedgerUnavailableException.class)
    public ResponseEntity<Map<String, Object>> handleLedgerUnavailable(
            sl.anbarrpay.coreapi.ledger.LedgerUnavailableException ex) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "ledger_unavailable", ex.getMessage(), null);
    }

    @ExceptionHandler(sl.anbarrpay.coreapi.ledger.LedgerWalletService.InsufficientFundsException.class)
    public ResponseEntity<Map<String, Object>> handleInsufficientFunds(
            sl.anbarrpay.coreapi.ledger.LedgerWalletService.InsufficientFundsException ex) {
        return problem(HttpStatus.CONFLICT, "insufficient_funds", ex.getMessage(), null);
    }

    // Without this handler the catch-all below would swallow
    // ResponseStatusException and turn intentional 4xx responses into 500s.
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.valueOf(ex.getStatusCode().value());
        String code = switch (status) {
            case BAD_REQUEST -> "invalid_request";
            case UNAUTHORIZED -> "unauthorized";
            case FORBIDDEN -> "forbidden";
            case NOT_FOUND -> "not_found";
            case CONFLICT -> "conflict";
            default -> "error";
        };
        String message = ex.getReason() != null ? ex.getReason() : "Request failed.";
        return problem(status, code, message, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex) {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "An unexpected error occurred.", null);
    }

    private ResponseEntity<Map<String, Object>> problem(HttpStatus status, String code, String message, String field) {
        String requestId = UUID.randomUUID().toString();
        return ResponseEntity.status(status).body(
            ApiErrorBody.from(code, message, requestId, field).toMap()
        );
    }
}
