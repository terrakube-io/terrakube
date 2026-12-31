package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PullControllerTest {
    @Test
    void oneLookupServesAllWaitersAndRetriesAfterAnOutage() {
        PullExecutorService service = mock();
        PullIdentity identities = mock();
        var controller = new PullController(identities, service);
        controller.deliver();
        verifyNoInteractions(service);

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        when(identities.authenticate(any(), eq("request"), anyString())).thenAnswer(invocation ->
                new PullIdentity.Command(new PullIdentity.Runner(invocation.getArgument(0).toString(), "agent"), "key"));
        var waiting = controller.request(first, "first");
        var other = controller.request(second, "second");
        var polls = ArgumentCaptor.forClass(String.class);
        verify(service, times(2)).waitForWork(any(), polls.capture(), eq("key"));
        var offer = new PullExecutorService.Offer("offer", Long.MAX_VALUE);
        when(service.offers()).thenThrow(new DataAccessResourceFailureException("offline"))
                .thenReturn(List.of(
                        new PullExecutorService.Delivery(polls.getAllValues().getFirst(), second.toString(), offer),
                        new PullExecutorService.Delivery(polls.getValue(), second.toString(), offer)));
        controller.deliver();
        assertFalse(other.hasResult());
        controller.deliver();
        verify(service, times(2)).offers();
        assertFalse(waiting.hasResult());
        var result = assertInstanceOf(ResponseEntity.class, other.getResult());
        assertEquals(offer, result.getBody());
        assertEquals("no-store", result.getHeaders().getCacheControl());
    }
}
