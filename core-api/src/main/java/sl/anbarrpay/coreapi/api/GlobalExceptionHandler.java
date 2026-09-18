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
