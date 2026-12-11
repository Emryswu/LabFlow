package com.arthur.labops.common;

import org.springframework.http.HttpStatus;

/**
 * 一种预期内的失败，API 会原样告诉调用方：给前端的稳定错误码、给用户看的中文提示，
 * 以及 HTTP 状态码。{@link GlobalExceptionHandler} 把它转成 {@link ApiError} 响应体。
 *
 * <p>用以状态码命名的工厂方法抛出，例如
 * {@code throw BusinessException.conflict("RESERVATION_CONFLICT", "该设备在所选时间段已有预约")}。
 */
public class BusinessException extends RuntimeException {

    private final String code;
    private final HttpStatus status;

    protected BusinessException(String code, String message, HttpStatus status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    /** 400：请求本身格式不对或超出范围。 */
    public static BusinessException badRequest(String code, String message) {
        return new BusinessException(code, message, HttpStatus.BAD_REQUEST);
    }

    /** 401：调用方没有登录（或登录已失效）。 */
    public static BusinessException unauthorized(String code, String message) {
        return new BusinessException(code, message, HttpStatus.UNAUTHORIZED);
    }

    /** 403：已登录，但角色或归属关系不允许这样做。 */
    public static BusinessException forbidden(String code, String message) {
        return new BusinessException(code, message, HttpStatus.FORBIDDEN);
    }

    /** 404：请求指向的记录不存在。 */
    public static BusinessException notFound(String code, String message) {
        return new BusinessException(code, message, HttpStatus.NOT_FOUND);
    }

    /** 409：请求合法，但和记录当前的状态冲突。 */
    public static BusinessException conflict(String code, String message) {
        return new BusinessException(code, message, HttpStatus.CONFLICT);
    }

    /** 429：调用方被限流了。 */
    public static BusinessException tooManyRequests(String code, String message) {
        return new BusinessException(code, message, HttpStatus.TOO_MANY_REQUESTS);
    }

    /** 503：依赖的服务（例如 Redis）连不上。 */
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
