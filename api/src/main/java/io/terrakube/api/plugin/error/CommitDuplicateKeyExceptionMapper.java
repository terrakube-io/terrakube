package io.terrakube.api.plugin.error;

import com.yahoo.elide.ElideErrorResponse;
import com.yahoo.elide.ElideErrors;
import com.yahoo.elide.core.exceptions.ErrorContext;
import com.yahoo.elide.core.exceptions.ExceptionMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * The 409 that {@link DataIntegrityExceptionMapper} gives for a unique-constraint violation, for one that only
 * surfaces when the transaction commits. Hibernate can defer an insert until then (on Postgres, for example, a new
 * workspace variable whose key already exists), so the constraint fails in {@code JpaTransactionManager.doCommit},
 * after Elide's flush, and Spring hands Elide a {@link DuplicateKeyException} instead of a
 * {@code TransactionException}. Without this mapper the request ended as a 500, which the UI shows as an outage
 * instead of an error on the form.
 *
 * <p>Typed on {@link DuplicateKeyException} itself: Elide only applies a mapper to the exact class it declares (or a
 * superclass of it), so a mapper for {@code DataIntegrityViolationException} would never see this subclass.
 */
@Slf4j
@Component
public class CommitDuplicateKeyExceptionMapper implements ExceptionMapper<DuplicateKeyException, ElideErrors> {

    @Override
    public ElideErrorResponse<ElideErrors> toErrorResponse(DuplicateKeyException exception, ErrorContext errorContext) {
        log.warn("Rejecting request due to a unique constraint violation on commit: {}", exception.getMostSpecificCause().getMessage());
        return ElideErrorResponse.status(409)
                .errors(errors -> errors.error(error -> error.message(
                        "This operation conflicts with data that already exists.")));
    }
}
