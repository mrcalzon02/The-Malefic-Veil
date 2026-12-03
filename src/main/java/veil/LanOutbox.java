package veil;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Per-peer FIFO for the LAN host. World ticks fail closed without blocking the
 * simulation; the peer's own socket worker may wait for room while streaming a
 * large initial world snapshot or an authoritative command response.
 */
final class LanOutbox implements AutoCloseable {
    // Retain headroom for live host broadcasts during a multi-hundred-frame join.
    // Still bounded; a peer that cannot drain its queue is disconnected.
    private static final int MAX_PENDING = 1024;
    private static final int MAX_LINE = 16384;
    private static final int RELIABLE_WAIT_SECONDS = 4;
    private static final int TERMINAL_GRACE_MS = 500;
    private final ArrayBlockingQueue<String> pending = new ArrayBlockingQueue<>(MAX_PENDING);
    private final Socket socket;
    private final Thread writer;
    private volatile boolean closed;
    private volatile String terminalFrame;

    LanOutbox(PrintWriter out, Socket socket) {
        this.socket = socket;
        writer = new Thread(() -> {
            try {
                while (!closed) {
                    String message = pending.take();
                    String terminal = terminalFrame;
                    out.println(terminal == null ? message : terminal);
                    if (out.checkError() || terminal != null) break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                close();
            }
        }, "veil-lan-output");
        writer.setDaemon(true);
        writer.start();
    }

    /** Nonblocking for host ticks: slow peers are disconnected, not allowed to stall the world. */
    void send(String message) { enqueue(message, false); }

    /** Backpressure for one peer's initial snapshot and direct command replies. */
    boolean sendReliable(String message) { return enqueue(message, true); }

    /** Schedule one final notice on the same writer as every other frame. */
    synchronized void finish(HostDisconnect reason) {
        if (closed || finishing()) return;
        terminalFrame = reason.frame();
        // A kicked player must close promptly even with a snapshot backlog.
        pending.clear();
        pending.offer(terminalFrame);
    }

    boolean finishing() { return terminalFrame != null; }

    static long terminalDeadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TERMINAL_GRACE_MS);
    }

    void awaitTerminal(long deadline) {
        try {
            long left = deadline - System.nanoTime();
            if (left > 0) TimeUnit.NANOSECONDS.timedJoin(writer, left);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (writer.isAlive()) stop(true);
        }
    }

    private boolean enqueue(String message, boolean reliable) {
        if (closed || finishing()) return false;
        if (message == null || message.length() > MAX_LINE) { close(); return false; }
        try {
            boolean queued = reliable
                ? pending.offer(message, RELIABLE_WAIT_SECONDS, TimeUnit.SECONDS)
                : pending.offer(message);
            if (!queued && !finishing()) close();
            return queued;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            close();
            return false;
        }
    }

    private void stop(boolean abort) {
        synchronized (this) {
            if (closed && !abort) return;
            closed = true;
        }
        writer.interrupt();
        // Abortive SSL close avoids waiting for the stalled writer's record lock.
        if (abort) try { socket.setSoLinger(true, 0); } catch (IOException ignored) { }
        try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public void close() { stop(false); }
}
