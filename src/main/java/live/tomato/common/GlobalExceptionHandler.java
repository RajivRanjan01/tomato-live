package live.tomato.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    public record Failure(String code, String message, Map<String, String> details, Instant timestamp) {}

    private final ObjectMapper mapper;

    public GlobalExceptionHandler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    private Failure failure(HttpStatus status, String message, Map<String, String> details) {
        return new Failure(status.name(), message, details, Instant.now());
    }

    public void write(HttpServletResponse response, HttpStatus status) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), failure(status, status.getReasonPhrase(), Map.of()));
    }

    @ExceptionHandler(Conflict.class)
    ResponseEntity<Failure> conflict(Conflict error) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new Failure(error.code(), error.getMessage(), Map.of(), Instant.now()));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void disconnected(AsyncRequestNotUsableException error) {
        LoggerFactory.getLogger(getClass()).debug("Async response closed by client");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Failure> handle(Exception error) {
        var details = new TreeMap<String, String>();
        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        String message = "Unexpected server error";
        if (error instanceof MethodArgumentNotValidException invalid) {
            status = HttpStatus.BAD_REQUEST;
            message = "Request validation failed";
            invalid.getFieldErrors().forEach(field -> details.put(field.getField(), field.getDefaultMessage()));
        } else if (error instanceof HttpMessageNotReadableException) {
            status = HttpStatus.BAD_REQUEST;
            message = "Invalid JSON or field type";
        } else if (error instanceof ErrorResponse web) {
            status = HttpStatus.valueOf(web.getStatusCode().value());
            message = error instanceof ResponseStatusException ex && ex.getReason() != null
                    ? ex.getReason() : status.getReasonPhrase();
        } else {
            LoggerFactory.getLogger(getClass()).error("Request failed", error);
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(failure(status, message, details));
    }
}
