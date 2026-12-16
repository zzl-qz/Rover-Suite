# Rover External Plugin Runners (`RVRP` v1)

Zero-dependency external plugin runners for Rover Gateway's `ext-plugin-pre-req` plugin.
Write Gateway plugins in **Rust**, **Python**, **Go**, or **C++** with zero Java code.

## Binary-Frame Protocol (`RVRP` v1)

Every message is a 10-byte big-endian header followed by a UTF-8 JSON payload (`<= 1 MiB`):

| Offset | Size | Field |
| --- | --- | --- |
| 0..3 | 4B | Magic `'R','V','R','P'` |
| 4 | 1B | Version (`1`) |
| 5 | 1B | Type: `1=REQ_CALL`, `2=RESP_CALL`, `3=PING`, `4=PONG`, `255=ERROR` |
| 6..9 | 4B | `uint32` payload length (big-endian) |
| 10.. | N | UTF-8 JSON payload |

## Quick Start

### Rust Runner (zero crates, builds offline in ~1s)
```bash
cd ext-runners/rust-runner
cargo test --offline
cargo run --release -- --socket unix:///tmp/rover-rust.sock
# or TCP:
cargo run --release -- --socket tcp://127.0.0.1:19900
```

### Python 3 Runner (zero pip dependencies)
```bash
python3 ext-runners/python-runner/example_plugins.py --socket unix:///tmp/rover-py.sock
# or TCP:
python3 ext-runners/python-runner/example_plugins.py --socket tcp://127.0.0.1:19901
```

### Gateway YAML Route Example
```yaml
plugins:
  ext-plugin-pre-req:
    socket: unix:///tmp/rover-rust.sock
    timeoutMillis: 300
    poolSize: 8
    allowDegradation: false
    conf:
      - name: rust-guard
        value:
          header: X-Api-Token
          token: secret-token
      - name: rust-tag
        value:
          setHeaders:
            X-Edge-Lang: rust
          setRespHeaders:
            X-Powered-By-Ext: rover-rust-runner
```
