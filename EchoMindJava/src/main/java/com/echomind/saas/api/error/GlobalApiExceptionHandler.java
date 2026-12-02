package com.echomind.saas.api.error;

import com.echomind.saas.conversation.application.ConversationNotFoundException;
import com.echomind.saas.identity.application.InvalidCredentialsException;
import com.echomind.saas.identity.application.InvalidRefreshTokenException;
import com.echomind.saas.identity.application.TenantAccessDeniedException;
import com.echomind.saas.identity.application.TenantSelectionRequiredException;
import com.echomind.saas.platform.idempotency.IdempotencyConflictException;
import com.echomind.saas.rag.application.EmbeddingUnavailableException;
import com.echomind.saas.ratelimit.RateLimitDecision;
import com.echomind.saas.ratelimit.RateLimitExceededException;
import com.echomind.saas.ticket.application.IdempotencyInProgressException;
import com.echomind.saas.ticket.application.TicketConflictException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public final class GlobalApiExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalApiExceptionHandler.class);

    @ExceptionHandler(ResourceNotFoundException.class)
    ResponseEntity<ApiErrorResponse> resourceNotFound(
            ResourceNotFoundException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND,
                "resource not found", request, false);
    }

    @ExceptionHandler(ConversationNotFoundException.class)
    ResponseEntity<ApiErrorResponse> conversationNotFound(
            ConversationNotFoundException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.NOT_FOUND, ErrorCode.CONVERSATION_NOT_FOUND,
                "conversation not found", request, false);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiErrorResponse> storageUnavailable(
            DataAccessException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.STORAGE_UNAVAILABLE,
                "storage temporarily unavailable", request, true);
    }

    @ExceptionHandler(TenantAccessDeniedException.class)
    ResponseEntity<ApiErrorResponse> tenantDenied(
            TenantAccessDeniedException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.FORBIDDEN, ErrorCode.TENANT_ACCESS_DENIED,
                "tenant access denied", request, false);
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    ResponseEntity<ApiErrorResponse> invalidCredentials(
            InvalidCredentialsException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.UNAUTHORIZED, ErrorCode.INVALID_CREDENTIALS,
                "invalid credentials", request, false);
    }

    @ExceptionHandler(InvalidRefreshTokenException.class)
    ResponseEntity<ApiErrorResponse> invalidRefreshToken(
            InvalidRefreshTokenException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.UNAUTHORIZED, ErrorCode.INVALID_REFRESH_TOKEN,
                "invalid refresh token", request, false);
    }

    @ExceptionHandler(TenantSelectionRequiredException.class)
    ResponseEntity<ApiErrorResponse> tenantSelectionRequired(
            TenantSelectionRequiredException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.BAD_REQUEST, ErrorCode.TENANT_SELECTION_REQUIRED,
                "tenant selection required", request, false);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    ResponseEntity<ApiErrorResponse> idempotencyConflict(
            IdempotencyConflictException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT,
                "idempotency conflict", request, false);
    }

    @ExceptionHandler(IdempotencyInProgressException.class)
    ResponseEntity<ApiErrorResponse> idempotencyInProgress(
            IdempotencyInProgressException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_IN_PROGRESS,
                "request is still in progress", request, true);
    }

    @ExceptionHandler(TicketConflictException.class)
    ResponseEntity<ApiErrorResponse> ticketConflict(
            TicketConflictException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.CONFLICT, ErrorCode.TICKET_STATE_CONFLICT,
                "ticket state conflict", request, false);
    }

    @ExceptionHandler(EmbeddingUnavailableException.class)
    ResponseEntity<ApiErrorResponse> embeddingUnavailable(
            EmbeddingUnavailableException exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(
                HttpStatus.SERVICE_UNAVAILABLE,
                ErrorCode.EMBEDDING_UNAVAILABLE,
                "embedding model unavailable",
                request,
                true);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    ResponseEntity<ApiErrorResponse> rateLimited(
            RateLimitExceededException exception,
            HttpServletRequest request) {
        RateLimitDecision decision = exception.decision();
        long retryAfterSeconds = Math.max(1, decision.retryAfterSeconds());
        LOGGER.info("rate_limit_rejected endpoint={} requestId={}",
                exception.endpoint().key(), requestId(request));

        ResponseEntity.BodyBuilder response = ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", Long.toString(retryAfterSeconds))
                .header("X-RateLimit-Limit", Long.toString(decision.limit()))
                .header("X-RateLimit-Remaining", "0")
                .header("X-RateLimit-Reset", Long.toString(retryAfterSeconds));
        if (decision.degraded()) {
            response.header("X-RateLimit-Degraded", "true");
        }
        return response
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiErrorResponse(
                        ErrorCode.RATE_LIMITED.name(),
                        "rate limit exceeded",
                        requestId(request),
                        true));
    }

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class,
            MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            HandlerMethodValidationException.class,
            ConstraintViolationException.class,
            IllegalArgumentException.class
    })
    ResponseEntity<ApiErrorResponse> validation(
            Exception exception,
            HttpServletRequest request) {
        logDiagnostic(request, exception);
        return response(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED,
                "request validation failed", request, false);
    }

    private static ResponseEntity<ApiErrorResponse> response(
            HttpStatus status,
            ErrorCode code,
            String message,
            HttpServletRequest request,
            boolean retryable) {
        String requestId = requestId(request);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiErrorResponse(code.name(), message, requestId, retryable));
    }

    private static String requestId(HttpServletRequest request) {
        return RequestIdSanitizer.sanitize(request.getHeader("X-Request-Id"));
    }

    private static void logDiagnostic(HttpServletRequest request, Exception exception) {
        LOGGER.warn("api_error requestId={} exceptionClass={}",
                requestId(request), exception.getClass().getName());
    }
}
