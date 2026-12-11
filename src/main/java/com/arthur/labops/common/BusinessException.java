package com.arthur.labops.common;

import org.springframework.http.HttpStatus;

/**
 * An expected failure that the API reports to the caller as-is: a stable error
 * code for the frontend, a Chinese message for the user, and the HTTP status.
 * {@link GlobalExceptionHandler} turns it into an {@link ApiError} body.
 *
 * <p>Throw it through the factory named after the status, for example
 * {@code throw BusinessException.conflict("RESERVATION_CONFLICT", "该设备在所选时间段已有预约")}.
 */
public class BusinessException extends RuntimeException {

    private final String code;
    private final HttpStatus status;

    protected BusinessException(String code, String message, HttpStatus status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    /** 400: the request itself is malformed or out of range. */
    public static BusinessException badRequest(String code, String message) {
        return new BusinessException(code, message, HttpStatus.BAD_REQUEST);
    }

    /** 401: the caller is not (or no longer) signed in. */
    public static BusinessException unauthorized(String code, String message) {
        return new BusinessException(code, message, HttpStatus.UNAUTHORIZED);
    }

    /** 403: the caller is signed in but their role or ownership does not allow this. */
    public static BusinessException forbidden(String code, String message) {
        return new BusinessException(code, message, HttpStatus.FORBIDDEN);
    }

    /** 404: the record the request points at does not exist. */
    public static BusinessException notFound(String code, String message) {
        return new BusinessException(code, message, HttpStatus.NOT_FOUND);
    }

    /** 409: the request is valid but clashes with the record's current state. */
    public static BusinessException conflict(String code, String message) {
        return new BusinessException(code, message, HttpStatus.CONFLICT);
    }

    /** 429: the caller is being rate limited. */
    public static BusinessException tooManyRequests(String code, String message) {
        return new BusinessException(code, message, HttpStatus.TOO_MANY_REQUESTS);
    }

    /** 503: a backing service (Redis, for example) is unreachable. */
    public static BusinessException serviceUnavailable(String code, String message) {
        return new BusinessException(code, message, HttpStatus.SERVICE_UNAVAILABLE);
    }

    public String getCode() {
        return code;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
