package io.terrakube.api.plugin.binary;

import io.terrakube.api.plugin.storage.StorageTypeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BinaryInventoryTest {
    final StorageTypeService storage = mock(StorageTypeService.class);
    final BinaryCacheService cache = mock(BinaryCacheService.class);
    final BinaryCacheService.Coordinates c = BinaryCacheService.validateAndNormalize("terraform","1.7.1","linux","amd64");
    BinaryInventory inventory;

    @BeforeEach void setup() {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
        db.execute("create table binary_inventory(cache_key varchar primary key,object_identity varchar,digest varchar,"
                + "origin varchar,checked_ms bigint,verified_ms bigint)");
        db.execute("insert into binary_inventory(cache_key,origin) values('!inventory','new')");
        inventory = new BinaryInventory(db, storage);
        inventory.trustExisting = true;
        inventory.limit = 256;
        when(cache.validateAndNormalizeCoordinates("terraform","1.7.1","linux","amd64")).thenReturn(c);
        doAnswer(call -> {
            Consumer<String> accept = call.getArgument(0);
            accept.accept(c.key());
            accept.accept(c.key() + ".sha256");
            return null;
        }).when(storage).inventoryBinaries(any());
        when(storage.binaryIdentity(c.key())).thenReturn(Optional.of("v1"));
    }

    @Test void strictModeNeverImportsOnRestart() {
        inventory.trustExisting = false;
        assertTrue(inventory.initialize(cache));
        inventory.trustExisting = true;
        assertFalse(inventory.initialize(cache));
        assertTrue(inventory.find(c).isEmpty());
        verify(storage, never()).inventoryBinaries(any());
        assertTrue(inventory.claimWarmup());
        assertFalse(inventory.claimWarmup());
    }

    @Test void pinsFirstUseAndRepairsOnlyChangedContent() throws Exception {
        inventory.initialize(cache);
        assertFalse(inventory.find(c).orElseThrow().ready());
        when(storage.supportsPinnedBinary()).thenReturn(true);
        when(storage.pinnedBinary(c.key(),"v1")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        assertTrue(inventory.establish(c));
        inventory.scan(cache);
        verify(storage, times(1)).pinnedBinary(any(),any());
        String expected = inventory.find(c).orElseThrow().digest();
        when(storage.binaryIdentity(c.key())).thenReturn(Optional.of("v2"));
        when(storage.pinnedBinary(c.key(),"v2")).thenReturn(new ByteArrayInputStream(new byte[]{2}));
        inventory.scan(cache);
        assertEquals(expected, inventory.find(c).orElseThrow().digest());
        assertFalse(inventory.find(c).orElseThrow().ready());
        verify(cache).submitDownloadAsync("terraform","1.7.1","linux","amd64");
    }

    @Test void sharedRetryStateClearsAfterSuccessfulImport() {
        inventory.importFailed(true);
        assertEquals("retry", inventory.initializationState());
        inventory.importFailed(true);
        assertEquals("failed", inventory.initializationState());
        assertTrue(inventory.initialize(cache));
        inventory.importFailed(false);
        assertTrue(inventory.initialized());
    }

    @Test void badMetadataDoesNotAbortOtherImports() {
        var bad = BinaryCacheService.validateAndNormalize("terraform","1.7.2","linux","amd64");
        when(cache.validateAndNormalizeCoordinates("terraform","1.7.2","linux","amd64")).thenReturn(bad);
        doAnswer(call -> {
            Consumer<String> accept = call.getArgument(0);
            accept.accept(bad.key());
            accept.accept(c.key());
            return null;
        }).when(storage).inventoryBinaries(any());
        when(storage.binaryIdentity(bad.key())).thenThrow(new IllegalStateException());
        assertTrue(inventory.initialize(cache));
        assertTrue(inventory.find(bad).isEmpty());
        assertTrue(inventory.find(c).isPresent());
    }

    @Test void repairRetainsTrustedDigestAndDoesNotInvalidateReplacement() {
        inventory.initialize(cache);
        inventory.publish(c, "abc");
        var original = inventory.find(c).orElseThrow();
        assertTrue(inventory.markForRepair(original));
        var repair = inventory.find(c).orElseThrow();
        assertFalse(repair.ready());
        assertEquals("abc", repair.digest());
        when(storage.binaryIdentity(c.key())).thenReturn(Optional.of("v2"));
        inventory.publish(c, "abc");
        assertFalse(inventory.markForRepair(original));
        assertTrue(inventory.find(c).orElseThrow().ready());
    }
}
