package io.terrakube.executor.service.ssh;

import feign.Param;
import feign.RequestLine;

/** Reads SSH host keys the API and Redis-enabled executors pinned on first use (GHSA-rm8m-crfj-q73q). */
public interface SshHostKeyPinClient {

    /** The pinned key; the API answers 404 when the host has no pin. */
    @RequestLine("GET /internal/v1/ssh-host-key-pins?host={host}")
    PinnedHostKey getPin(@Param("host") String host);

    record PinnedHostKey(String key) {
    }
}
