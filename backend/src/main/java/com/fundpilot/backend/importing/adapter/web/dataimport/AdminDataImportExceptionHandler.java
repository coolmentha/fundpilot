package com.fundpilot.backend.importing.adapter.web.dataimport;

import com.fundpilot.backend.platform.web.ApiResponse;
import com.fundpilot.backend.platform.web.error.ErrorCode;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 必须先于全局兜底 advice 匹配，否则 HttpMessageNotReadableException 会被当成未预期异常返回 500。
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = AdminDataImportController.class)
class AdminDataImportExceptionHandler {

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiResponse<Void>> handleUnreadable(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest().body(ApiResponse.error(
                ErrorCode.DATA_IMPORT_INVALID.name(), "迁移包不是合法的 JSON 或字段类型不匹配"));
    }
}
