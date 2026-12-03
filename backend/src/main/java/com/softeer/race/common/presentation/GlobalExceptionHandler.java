package com.softeer.race.common.presentation;

import com.softeer.race.common.exception.BusinessException;
import com.softeer.race.common.exception.CommonErrorCode;
import com.softeer.race.common.exception.ErrorCode;
import com.softeer.race.common.presentation.dto.response.ValidationErrorResponse;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

// 모든 실패 응답을 ProblemDetail로 통일(RFC 9457)
// ResponseEntityExceptionHandler를 상속해 Spring MVC 내장 예외까지 같은 포맷으로 내린다
// 응답은 handleExceptionInternal을 거친다, 응답이 이미 커밋된 경우를 처리하고
// jakarta.servlet.error.exception 속성을 세팅해 서블릿 오류 처리 계층이 예외를 볼 수 있게 해준다
// @NullMarked는 재정의하는 스프링 메서드의 파라미터 널 계약을 맞추기 위한 것이다
@NullMarked
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String CODE = "code";
    private static final String ERRORS = "errors";

    @ExceptionHandler(BusinessException.class)
    public @Nullable ResponseEntity<Object> handleBusinessException(
            BusinessException exception, WebRequest request) {

        ErrorCode errorCode = exception.errorCode();
        log.warn("비즈니스 예외: {} - {} [{}]",
                errorCode.code(), exception.getMessage(), request.getDescription(false));

        ProblemDetail body = createProblemDetail(
                exception, errorCode.status(), exception.getMessage(), null, null, request);
        body.setProperty(CODE, errorCode.code());

        return handleExceptionInternal(exception, body, new HttpHeaders(), errorCode.status(), request);
    }

    /**
     * 낙관적 락 충돌
     * <p>
     * 버전 검사는 커밋 시점에 일어나 서비스 메서드 안에서는 잡을 수 없다. 그래서 여기서 받는다.
     * 다시 읽고 다시 시도하면 해소되는 실패라 서버 버그(500)와 갈라 409 로 답한다.
     */
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public @Nullable ResponseEntity<Object> handleOptimisticLockFailure(
            ObjectOptimisticLockingFailureException exception, WebRequest request) {

        ErrorCode errorCode = CommonErrorCode.CONCURRENT_MODIFICATION;
        log.warn("낙관적 락 충돌: {} [{}]", exception.getMessage(), request.getDescription(false));

        ProblemDetail body = createProblemDetail(
                exception, errorCode.status(), errorCode.message(), null, null, request);
        body.setProperty(CODE, errorCode.code());

        return handleExceptionInternal(exception, body, new HttpHeaders(), errorCode.status(), request);
    }

    @Override
    protected @Nullable ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {

        List<ValidationErrorResponse> errors = exception.getBindingResult().getAllErrors()
                .stream()
                .map(GlobalExceptionHandler::toValidationError)
                .toList();

        return handleExceptionInternal(
                exception, invalidRequest(exception, errors, request), headers, status, request);
    }

    // 잘못된 role 값이나 깨진 JSON은 역직렬화 단계에서 막혀 Bean Validation까지 가지 못한다
    // 필드별 사유를 채울 수 없으므로 errors는 비우되 응답 형식은 위와 동일하게 맞춘다
    @Override
    protected @Nullable ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {

        return handleExceptionInternal(
                exception, invalidRequest(exception, List.of(), request), headers, status, request);
    }

    // 이미 스트림을 보내던 응답의 만료는 정상이라 DEBUG 로만 남긴다(기본은 연결마다 WARN)
    // 커밋 전 만료는 진짜 늦은 요청이라 기본 처리(503)에 맡긴다
    @Override
    protected @Nullable ResponseEntity<Object> handleAsyncRequestTimeoutException(
            AsyncRequestTimeoutException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {

        if (request instanceof ServletWebRequest servletRequest
                && servletRequest.getResponse() != null
                && servletRequest.getResponse().isCommitted()) {
            log.debug("스트림 연결 만료 [{}]", request.getDescription(false));
            return null;
        }

        return super.handleAsyncRequestTimeoutException(exception, headers, status, request);
    }

    // 개별 파라미터 검증은 위 MethodArgumentNotValidException과 별개 경로라 둘 다 재정의해야 한다
    @Override
    protected @Nullable ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {

        List<ValidationErrorResponse> errors = exception.getParameterValidationResults().stream()
                .flatMap(GlobalExceptionHandler::toValidationErrors)
                .toList();

        return handleExceptionInternal(
                exception, invalidRequest(exception, errors, request), headers, status, request);
    }

    // 최후 방어선, 매핑되지 않은 예외는 서버 버그로 취급해 500으로 두고 원인은 로그에만 남긴다
    @ExceptionHandler(Exception.class)
    public @Nullable ResponseEntity<Object> handleUnexpectedException(
            Exception exception, WebRequest request) {

        log.error("처리되지 않은 예외 [{}]", request.getDescription(false), exception);

        ErrorCode errorCode = CommonErrorCode.INTERNAL_ERROR;
        ProblemDetail body = createProblemDetail(
                exception, errorCode.status(), errorCode.message(), null, null, request);
        body.setProperty(CODE, errorCode.code());

        return handleExceptionInternal(exception, body, new HttpHeaders(), errorCode.status(), request);
    }

    private ProblemDetail invalidRequest(
            Exception exception, List<ValidationErrorResponse> errors, WebRequest request) {

        log.warn("요청 검증 실패: {} [{}]", errors, request.getDescription(false));

        ErrorCode errorCode = CommonErrorCode.INVALID_REQUEST;
        ProblemDetail body = createProblemDetail(
                exception, errorCode.status(), errorCode.message(), null, null, request);
        body.setProperty(CODE, errorCode.code());
        body.setProperty(ERRORS, errors);
        return body;
    }

    // @Valid 객체 파라미터만 실제 필드명을 알 수 있고, 단순 파라미터는 파라미터명뿐이다
    private static Stream<ValidationErrorResponse> toValidationErrors(
            ParameterValidationResult result) {

        if (result instanceof ParameterErrors parameterErrors) {
            return parameterErrors.getAllErrors().stream()
                    .map(GlobalExceptionHandler::toValidationError);
        }
        String field = Objects.requireNonNullElse(
                result.getMethodParameter().getParameterName(), "unknown");
        return result.getResolvableErrors().stream()
                .map(error -> new ValidationErrorResponse(field, error.getDefaultMessage()));
    }

    // 필드 단위가 아닌 클래스 레벨 검증(교차 필드 제약 등)은 FieldError가 아니라 ObjectError로 온다
    private static ValidationErrorResponse toValidationError(ObjectError error) {
        String field = error instanceof FieldError fieldError
                ? fieldError.getField()
                : error.getObjectName();
        return new ValidationErrorResponse(field, error.getDefaultMessage());
    }
}
