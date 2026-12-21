package io.terrakube.executor.service.mode.online;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates dispatch-rejection exceptions on the executor's online dispatch endpoint
 * ({@code /api/v1/terraform-rs}) into the bodyless status codes expected by the API scheduler.
 */
@Slf4j
@RestControllerAdvice(assignableTypes = OnlineModeServiceImpl.class)
public class ExecutorExceptionHandler {

    @ExceptionHandler(TaskRejectedException.class)
    public ResponseEntity<Void> handleTaskRejected(TaskRejectedException e) {
        log.warn("Executor pool rejected job submission: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
