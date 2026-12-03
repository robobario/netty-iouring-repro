package dev.repro.iouring;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringServerSocketChannel;

import java.util.concurrent.TimeUnit;

/**
 * Minimal reproducer for a non-deterministic native heap corruption observed when
 * repeatedly creating, binding and shutting down io_uring-backed Netty event loop
 * groups. No application logic involved: two independent boss/worker group pairs
 * are started, bound to an ephemeral port, and shut down with a zero quiet period,
 * in a tight loop within a single JVM.
 *
 * <p>Observed failure: the JVM aborts (exit code 134 / SIGABRT) with glibc reporting:
 * <pre>tcache_thread_shutdown(): unaligned tcache chunk detected</pre>
 *
 * <p>A coredump backtrace of the aborting thread shows no JVM/JNI frames at all,
 * only libc thread-teardown frames:
 * <pre>
 * __pthread_kill_implementation -&gt; raise -&gt; abort -&gt; __libc_message_impl.cold
 *   -&gt; malloc_printerr -&gt; __malloc_arena_thread_freeres -&gt; start_thread -&gt; __clone3
 * </pre>
 * indicating the corruption happens in a native thread not attached to the JVM
 * (likely an io_uring internal worker/wakeup thread), and is only detected later
 * when that thread exits and glibc tears down its malloc tcache.
 */
public final class IoUringCrashRepro {

    public static void main(String[] args) throws Exception {
        if (!IoUring.isAvailable()) {
            throw new IllegalStateException("io_uring not available: " + IoUring.unavailabilityCause());
        }

        int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 2000;
        for (int i = 0; i < iterations; i++) {
            runOneCycle(i);
            if (i % 50 == 0) {
                System.out.println("completed iteration " + i);
            }
        }
        System.out.println("done, no crash after " + iterations + " iterations");
    }

    private static void runOneCycle(int i) throws Exception {
        Groups management = Groups.start();
        Groups proxy = Groups.start();

        try {
            management.bind(0).sync();
            proxy.bind(0).sync();
        }
        finally {
            management.shutdownNow();
            proxy.shutdownNow();
        }
    }

    private record Groups(EventLoopGroup boss, EventLoopGroup worker) {

        static Groups start() {
            var ioHandlerFactory = IoUringIoHandler.newFactory();
            var boss = new MultiThreadIoEventLoopGroup(1, ioHandlerFactory);
            var worker = new MultiThreadIoEventLoopGroup(0, ioHandlerFactory);
            return new Groups(boss, worker);
        }

        ChannelFuture bind(int port) {
            return new ServerBootstrap()
                    .group(boss, worker)
                    .channel(IoUringServerSocketChannel.class)
                    .childHandler(new ChannelInboundHandlerAdapter())
                    .bind(port);
        }

        void shutdownNow() throws InterruptedException {
            var f1 = boss.shutdownGracefully(0, 0, TimeUnit.NANOSECONDS);
            var f2 = worker.shutdownGracefully(0, 0, TimeUnit.NANOSECONDS);
            f1.await(5, TimeUnit.SECONDS);
            f2.await(5, TimeUnit.SECONDS);
        }
    }
}
