# SSH host key verification

The API, the registry and the executor clone git repositories over SSH when a workspace or a module uses an SSH key. Each clone checks the git server's host key before anything is fetched (GHSA-rm8m-crfj-q73q). Before this, any host key was accepted, so whoever could redirect the connection could serve their own repository.

## Which key is trusted

For each connection, in this order:

1. A key marked `@revoked` in the known_hosts file is refused.
2. If the host is listed in the **built-in keys** or the **known_hosts file**, it must offer one of the keys listed for it. A pin is not consulted. Host certificates are not supported: a host named only by an `@cert-authority` line is refused.
3. Otherwise the host must offer the key **pinned** for it.
4. A host with no pin is pinned on first use by the API (module refresh) or the legacy Redis-enabled executor (workspace clone). When `ExecutorRedisEnabled=false` (`io.terrakube.executor.redis.enabled=false`, zero-secret mode), the executor has no Redis access (`canPin() == false`) and uses read-only `ApiSshHostKeyPins`, so it does not pin unknown SSH hosts on first use — pre-populate those host keys in the `known_hosts` file or allow the API to pin them first. The registry never pins: it refuses a host until the API or a legacy executor has pinned it, or until it is in the `known_hosts` file.

If the pin store can't be reached (Redis for the API and legacy executor, the API for the registry and `ExecutorRedisEnabled=false` executors), the clone is refused.

No OpenSSH config file is read, neither `~/.ssh/config` nor one next to the clone's key. Job code runs as the same user as the executor and could write one, and directives such as `HostName`, `Port` or `ProxyJump` would send a clone of a trusted host to another server, whose key would then be checked, and pinned on first use, under that server's name. Put host keys in the known_hosts file instead.

Built-in keys: `github.com`, `gitlab.com`, `bitbucket.org`, `ssh.bitbucket.org`, `ssh.dev.azure.com`, `vs-ssh.visualstudio.com`, and the SSH-over-443 endpoints `[ssh.github.com]:443`, `[altssh.gitlab.com]:443` and `[altssh.bitbucket.org]:443`.

Pins are kept in the Redis hash `terrakube:ssh-host-key-pins`, keyed like known_hosts: `host` for port 22, `[host]:port` otherwise.

- **Signed with the internal secret.** Each pin is stored with an HMAC keyed from `InternalSecret`. Code that can write to Redis but doesn't know that secret can't plant a pin: a pin that fails the check refuses the clone. Without an internal secret, nothing can be pinned.
- **At most 10,000 pins.** Beyond that, new hosts are refused until you add them to the known_hosts file.
- **Lost pins are pinned again.** If Redis loses its data (no persistence, a failover, eviction), the next clone of each host pins again. Run Redis with an eviction policy that keeps keys without a TTL (`noeviction` or `volatile-*`).

## Configuration

Set the same values on the API, the registry and the executor.

| Property | Env | Default | Effect |
|---|---|---|---|
| `io.terrakube.ssh.known-hosts-file` | `TerrakubeSshKnownHostsFile` | empty | Path to a known_hosts file in OpenSSH format (plain, hashed and wildcard host names, `@revoked`). If the file is set but can't be read, the service doesn't start. |
| `io.terrakube.ssh.host-key-verification` | `TerrakubeSshHostKeyVerification` | `true` | `false` accepts any host key, as before. Use it only to recover from an outage, and turn it back on. |

Write the file with `ssh-keyscan` and check its fingerprints against the ones your git server publishes:

```bash
ssh-keyscan -p 2222 git.example.com > known_hosts
ssh-keygen -lf known_hosts
```

Mount it into all three services, for example from a ConfigMap, and set `TerrakubeSshKnownHostsFile` to its path.

The file is read once, when the service starts. After you change it (for example by updating the ConfigMap), restart the API, the registry and the executor.

## When you rotate the internal secret

The pins are signed with a key derived from `InternalSecret`. After you change that secret, every existing pin fails the check and clones of those hosts are refused with `... is not authentic`. Built-in hosts and hosts in the known_hosts file are not affected.

Clear the pins once the API and the executor run with the new secret, and the next clone of each host pins it again:

```bash
redis-cli DEL terrakube:ssh-host-key-pins
```

Clearing the pins means each host is trusted on first use again. To avoid that window for a host you care about, add it to the known_hosts file before you rotate the secret.

## When a server changes its key

A clone of a host whose key changed fails with `Refusing SSH host <host>: host key changed to <fingerprint>`. After you have confirmed the new key with the server's owner, do one of these:

- Add the new key to the known_hosts file. A host listed there is checked against the file only, so the old pin no longer matters.
- Delete the pin, and the next clone pins the key it sees: `redis-cli HDEL terrakube:ssh-host-key-pins '[git.example.com]:2222'`.

## Not covered

Anyone who can write to Redis can still delete pins, or replace them with values that fail the check, which blocks clones of those hosts.


`terraform init` in the executor fetches `git::ssh://` module sources with its own SSH command, outside this check.
