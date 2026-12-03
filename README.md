# netty-iouring-tcache-crash

Minimal reproducer for a non-deterministic native heap corruption in Netty's
`netty-transport-native-io_uring` transport.

## Symptom

JVM aborts (exit code 134 / SIGABRT). glibc reports:

```
tcache_thread_shutdown(): unaligned tcache chunk detected
```

A coredump backtrace of the aborting thread shows only libc thread-teardown
frames, no JVM/JNI frames:

```
__pthread_kill_implementation -> raise -> abort -> __libc_message_impl.cold
  -> malloc_printerr -> __malloc_arena_thread_freeres -> start_thread -> __clone3
```

This indicates the heap corruption happens in a native thread not attached to
the JVM (likely an io_uring internal worker/wakeup thread), and is only
detected later, non-deterministically, when that thread exits and glibc tears
down its per-thread malloc tcache.

## What the reproducer does

Repeatedly, in a tight loop within a single JVM:

1. Starts two independent io_uring-backed `MultiThreadIoEventLoopGroup`
   boss/worker pairs.
2. Binds each to an ephemeral port via `ServerBootstrap`.
3. Shuts both down with a zero quiet period / zero timeout.

No application logic, no traffic sent over the bound sockets. See
[`IoUringCrashRepro.java`](src/main/java/dev/repro/iouring/IoUringCrashRepro.java).

## Running

Requires Linux with io_uring support and JDK 21+.

```
mvn -q exec:java -Dexec.args=2000
```

The argument is the number of iterations to attempt (default 2000). The crash
is non-deterministic; on the environment it was found on it typically occurs
within a few hundred iterations.

## Environment it was found on

- Kernel: `7.3.6-300.fc45.x86_64`
- glibc: `2.44-2.fc45`
- Netty: `4.2.21.Final`
- JDK: Temurin 21.0.13.1+2

## Related

Checked `CVE-2026-142439` (use-after-free in io_uring's `RECVSEND_BUNDLE`
feature) — does not apply here: that feature defaults to disabled
(`io.netty.iouring.recvsendBundleEnabled=false`) and this reproducer never
enables it, and the fix landed before the Netty version used here
(4.2.21.Final, fix in 4.2.19.Final).
