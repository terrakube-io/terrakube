package io.terrakube.api.plugin.binary;

import io.terrakube.api.plugin.binary.BinaryCacheService.Coordinates;
import io.terrakube.api.plugin.storage.StorageTypeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

@Component
@RequiredArgsConstructor
@Slf4j
public class BinaryInventory {
    private final JdbcTemplate db;
    private final StorageTypeService storage;
    @Value("${io.terrakube.binary-cache.trust-existing:true}") boolean trustExisting;
    @Value("${io.terrakube.binary-cache.max-extracted-bytes:536870912}") long limit;

    record Entry(String key, String identity, String digest, String origin) {
        boolean ready() { return digest != null && !"repair".equals(origin); }
    }

    // Collapse simultaneous startup events across replicas, including restarts with persisted triggers.
    boolean claimWarmup() {
        long now = System.currentTimeMillis();
        return db.update("update binary_inventory set checked_ms=? where cache_key='!inventory' "
                + "and (checked_ms is null or checked_ms < ?)", now, now - 300000L) == 1;
    }

    boolean initialized() {
        return "done".equals(initializationState());
    }

    String initializationState() {
        return db.queryForObject("select origin from binary_inventory where cache_key='!inventory'", String.class);
    }

    // Called after the import transaction rolls back. All API replicas see the same grace period.
    void importFailed(boolean retryScheduled) {
        db.update("update binary_inventory set origin=case when origin='new' and ?=1 then 'retry' else 'failed' end "
                + "where cache_key='!inventory' and origin<>'done'", retryScheduled ? 1 : 0);
    }

    // The conditional update locks the marker until the whole import commits or rolls back.
    @Transactional
    public boolean initialize(BinaryCacheService cache) {
        if (db.update("update binary_inventory set origin='done' where cache_key='!inventory' and origin<>'done'") == 0)
            return false;
        if (trustExisting) storage.inventoryBinaries(key -> {
            Coordinates c = parse(cache, key);
            if (c == null) return;
            String identity;
            String digest;
            try {
                identity = storage.binaryIdentity(key).orElse(null);
                if (identity == null) return;
                digest = storage.getCachedBinaryChecksum(c.tool(), c.version(), c.os(), c.arch())
                        .filter(s -> s.matches("[a-fA-F0-9]{64}")).orElse(null);
            } catch (RuntimeException failure) {
                log.warn("Skipping unreadable binary {} during import ({})", key, failure.getClass().getSimpleName());
                return;
            }
            db.update("insert into binary_inventory(cache_key,object_identity,digest,origin,checked_ms) values(?,?,?,?,?)",
                    key, identity, digest, "import", System.currentTimeMillis());
        });
        return true;
    }

    static Coordinates parse(BinaryCacheService cache, String key) {
        String[] parts = key.split("[/_]", -1);
        if (parts.length != 5 || !parts[0].equals(parts[4])) return null;
        try {
            var c = cache.validateAndNormalizeCoordinates(parts[0], parts[1], parts[2], parts[3]);
            return key.equals(c.key()) ? c : null;
        } catch (IllegalArgumentException ignored) { return null; }
    }

    Optional<Entry> find(Coordinates c) {
        return db.query("select object_identity,digest,origin from binary_inventory where cache_key=?",
                (rs, n) -> new Entry(c.key(), rs.getString(1), rs.getString(2), rs.getString(3)), c.key())
                .stream().findFirst();
    }

    // No execution of unverified legacy data when a store cannot bind a read to the original object.
    boolean establish(Coordinates c) throws Exception {
        Entry row = find(c).orElse(null);
        if (row == null || !"import".equals(row.origin) || row.digest != null || !storage.supportsPinnedBinary()
                || !storage.binaryIdentity(row.key).filter(row.identity::equals).isPresent()) return false;
        String digest = hash(row.key, row.identity);
        if (!storage.binaryIdentity(row.key).filter(row.identity::equals).isPresent()) return false;
        return db.update("update binary_inventory set digest=?, verified_ms=? where cache_key=? and digest is null and object_identity=?",
                digest, System.currentTimeMillis(), row.key, row.identity) == 1;
    }

    private String hash(String key, String identity) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = storage.pinnedBinary(key, identity)) {
            byte[] buffer = new byte[65536];
            long total = 0;
            for (int n; (n = in.read(buffer)) >= 0;) {
                if ((total += n) > limit) throw new IOException("Binary exceeds size limit");
                sha.update(buffer, 0, n);
            }
            if (total == 0) throw new IOException("Empty binary");
            log.info("Verified {} bytes for {}", total, key);
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    void publish(Coordinates c, String digest) {
        String identity = storage.binaryIdentity(c.key()).orElseThrow();
        long now = System.currentTimeMillis();
        if (db.update("update binary_inventory set object_identity=?,digest=?,origin='upstream',verified_ms=?,checked_ms=? "
                + "where cache_key=? and (digest is null or lower(digest)=?)", identity, digest, now, now, c.key(), digest) == 0)
            db.update("insert into binary_inventory(cache_key,object_identity,digest,origin,verified_ms,checked_ms) values(?,?,?,?,?,?)",
                    c.key(), identity, digest, "upstream", now, now);
    }

    void scan(BinaryCacheService cache) {
        String after = "!inventory";
        long start = System.currentTimeMillis();
        int failures = 0, inspected = 0;
        while (true) {
            String cursor = after;
            var batch = db.query("select cache_key,object_identity,digest,origin from binary_inventory where cache_key>? order by cache_key",
                    ps -> { ps.setString(1, cursor); ps.setMaxRows(100); },
                    (rs, n) -> new Entry(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)));
            if (batch.isEmpty()) break;
            for (Entry row : batch) {
                after = row.key;
                Coordinates c = parse(cache, row.key);
                if (c == null) continue;
                try {
                    inspect(cache, row, c);
                    inspected++;
                } catch (Exception transientFailure) {
                    failures++;
                    log.warn("Will retry metadata check for {}", row.key);
                }
            }
        }
        log.info("Binary inventory checked {} objects with {} errors in {} ms", inspected, failures, System.currentTimeMillis()-start);
    }

    private void inspect(BinaryCacheService cache, Entry row, Coordinates c) throws Exception {
        String identity = storage.binaryIdentity(row.key).orElse(null);
        long now = System.currentTimeMillis();
        if (!"repair".equals(row.origin) && row.identity.equals(identity)) {
            db.update("update binary_inventory set checked_ms=? where cache_key=?", now, row.key);
            return;
        }
        if (identity != null && row.ready() && storage.supportsPinnedBinary()
                && row.digest.equalsIgnoreCase(hash(row.key, identity))) {
            db.update("update binary_inventory set object_identity=?,verified_ms=?,checked_ms=? where cache_key=? and object_identity=?",
                    identity, now, now, row.key, row.identity);
            return;
        }
        if (markForRepair(row)) cache.submitDownloadAsync(c.tool(), c.version(), c.os(), c.arch());
    }

    boolean markForRepair(Entry row) {
        // A concurrent publisher may already have replaced the missing object.
        int changed = db.update("update binary_inventory set origin='repair',checked_ms=? where cache_key=? and object_identity=?",
                System.currentTimeMillis(), row.key, row.identity);
        if (changed > 0) log.warn("Binary cache requires verified repair for {}", row.key);
        return changed > 0;
    }
}
