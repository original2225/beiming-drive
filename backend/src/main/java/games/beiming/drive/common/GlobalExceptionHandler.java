package games.beiming.drive.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(DriveException.class)
    public ResponseEntity<ApiResponse<Void>> handleDrive(DriveException e) {
        HttpStatus status = switch (e.errorCode()) {
            case UNAUTHORIZED, BAD_CREDENTIALS, ACCOUNT_DISABLED -> HttpStatus.UNAUTHORIZED;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND, UPLOAD_SESSION_GONE -> HttpStatus.NOT_FOUND;
            case CONFLICT, STATE_CONFLICT, QUOTA_EXCEEDED -> HttpStatus.CONFLICT;
            case BAD_REQUEST, CHUNK_OUT_OF_RANGE -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        return ResponseEntity.status(status)
                .body(ApiResponse.fail(e.errorCode().code(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest()
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST.code(), detail));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST.code(), "文件超过单次上传上限"));
    }

    /**
     * 唯一约束冲突。
     *
     * 之前这类错误会落到下面的兜底 handler，把
     * 「duplicate key value violates unique constraint "drv_user_email_key"」
     * 原样吐给客户端 —— 既难读，又把表名/约束名漏出去了。
     * 最常见的来源是重复注册邮箱，这里翻译成人话。
     */
    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicate(
            org.springframework.dao.DuplicateKeyException e) {
        String m = String.valueOf(e.getMessage());
        String msg = m.contains("drv_user_email_key") ? "这个邮箱已经注册过了"
                : m.contains("drv_register_whitelist") ? "这条白名单已经存在了"
                : "数据已存在，请不要重复提交";
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.fail(ErrorCode.CONFLICT.code(), msg));
    }

    /**
     * 路由不存在 / 方法不对。
     *
     * <p>这两个不接的话会落到下面的兜底 handler，返回 500 ——
     * 排错时「路径写错」和「服务端代码炸了」长得一模一样，
     * 会往完全错的方向查（实测浪费了好几轮：ACL 端点其实是
     * {@code /admin/nodes/{id}/acl}，写成了 {@code /files/{id}/acl}）。
     * 404/405 一眼就能区分开。
     */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoRoute(
            org.springframework.web.servlet.resource.NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.fail(ErrorCode.NOT_FOUND.code(), "接口不存在：" + e.getResourcePath()));
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethod(
            org.springframework.web.HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST.code(),
                        "这个地址不支持 " + e.getMethod() + " 方法"));
    }

    /**
     * 路径参数类型不对。
     *
     * <p>典型场景：{@code GET /files/mkdir} 被 {@code GET /files/{id}} 接住，
     * 然后 {@code "mkdir"} 转 Long 失败。不接的话就是 500，
     * 看起来像服务端炸了，其实是「这个地址不该这么请求」——该是 400。
     */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST.code(),
                        "参数 " + e.getName() + " 格式不对"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleAny(Exception e) {
        log.error("unhandled error", e);
        // 本地原型阶段把异常类型带出来，便于定位；上生产前收紧为通用文案。
        String detail = e.getClass().getSimpleName()
                + (e.getMessage() == null ? "" : ": " + e.getMessage());
        if (detail.length() > 300) detail = detail.substring(0, 300);
        return ResponseEntity.internalServerError()
                .body(ApiResponse.fail(ErrorCode.INTERNAL.code(), detail));
    }
}