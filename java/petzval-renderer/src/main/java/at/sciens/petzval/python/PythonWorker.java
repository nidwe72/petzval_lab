package at.sciens.petzval.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleConsumer;

/**
 * Long-lived Python sidecar worker — SPEC §4.3 + §8.2.B, Phase 11.A skeleton.
 *
 * <p>Drives a single Python subprocess (the {@code petzval_worker.py} script
 * shipped as a Java resource) over its stdin/stdout. Wire format is the
 * length-prefixed binary framing locked in by the rubber-duck conversation:
 *
 * <pre>
 *   [u64 big-endian: header_len]
 *   [header_len bytes: JSON header (UTF-8)]
 *   [u64 big-endian: payload_len]
 *   [payload_len bytes: raw binary payload]
 * </pre>
 *
 * <p>Phase 11.A only implements the plumbing: ping/pong + echo + shutdown.
 * Later phases will add a {@code blind-deblur} op (11.C onwards) and
 * {@code cancel} (11.E).
 *
 * <p>Thread model: requests are serialized by the {@code synchronized}
 * methods. Only one request can be in flight at a time — fine because DPIR
 * is the heavy op and we never want two of them running concurrently anyway.
 * Worker stderr is drained by a daemon thread that pipes lines into our slf4j
 * logger under the {@code [py]} prefix.
 */
public final class PythonWorker implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(PythonWorker.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Sanity-check ceiling on inbound JSON header size (16 MB). */
    private static final long MAX_HEADER_LEN = 16L * 1024 * 1024;

    /** Sanity-check ceiling on inbound payload size (2 GB - 1). */
    private static final long MAX_PAYLOAD_LEN = Integer.MAX_VALUE;

    private final String pythonExecutable;
    private final Path workerScript;

    private Process process;
    private DataOutputStream out;
    private DataInputStream in;
    private Thread stderrReader;

    public PythonWorker(String pythonExecutable, Path workerScript) {
        this.pythonExecutable = pythonExecutable;
        this.workerScript = workerScript;
    }

    // ---- lifecycle ---------------------------------------------------------

    /**
     * Spawn the worker and verify it responds to a ping. Throws if the
     * worker fails to start or fails the ping handshake.
     */
    public synchronized void start() throws IOException {
        if (process != null) {
            throw new IllegalStateException("worker already started");
        }
        LOG.info("starting python worker: {} {}", pythonExecutable, workerScript);
        ProcessBuilder pb = new ProcessBuilder(
                pythonExecutable, workerScript.toString());
        pb.redirectErrorStream(false);
        process = pb.start();
        out = new DataOutputStream(
                new BufferedOutputStream(process.getOutputStream()));
        in = new DataInputStream(
                new BufferedInputStream(process.getInputStream()));
        startStderrReader();

        Frame pong = sendInternal(Map.of("op", "ping"), null);
        Object replyOp = pong.header().get("op");
        if (!"pong".equals(replyOp)) {
            throw new IOException("expected pong, got: " + pong.header());
        }
        LOG.info("python worker ready (pid {})", process.pid());
    }

    /**
     * Send a request, get the next response. Caller is responsible for not
     * overlapping calls (the {@code synchronized} keyword enforces this on a
     * single instance).
     */
    public synchronized Frame send(Map<String, Object> header, byte[] payload)
            throws IOException {
        if (process == null) {
            throw new IllegalStateException("worker not started");
        }
        if (!process.isAlive()) {
            throw new IOException("python worker is not alive (exit code "
                    + process.exitValue() + ")");
        }
        return sendInternal(header, payload);
    }

    /**
     * Like {@link #send(Map, byte[])}, but forwards interleaved {@code
     * progress} frames (Phase 11.N) to {@code onProgress} and keeps reading
     * until the terminal frame. Used by the DeepInv module so its per-tile
     * worker progress drives a live percentage. {@code onProgress} may be null.
     */
    public synchronized Frame send(Map<String, Object> header, byte[] payload,
                                   DoubleConsumer onProgress) throws IOException {
        if (process == null) {
            throw new IllegalStateException("worker not started");
        }
        if (!process.isAlive()) {
            throw new IOException("python worker is not alive (exit code "
                    + process.exitValue() + ")");
        }
        Map<String, Object> hdr = new HashMap<>(header);
        hdr.putIfAbsent("rid", UUID.randomUUID().toString());
        writeFrame(out, hdr, payload);
        while (true) {
            Frame f = readFrame(in);
            if ("progress".equals(f.header().get("op"))) {
                Object d = f.header().get("done");
                if (onProgress != null && d instanceof Number) {
                    onProgress.accept(((Number) d).doubleValue());
                }
                continue;
            }
            return f;
        }
    }

    private Frame sendInternal(Map<String, Object> header, byte[] payload)
            throws IOException {
        Map<String, Object> hdr = new HashMap<>(header);
        hdr.putIfAbsent("rid", UUID.randomUUID().toString());
        writeFrame(out, hdr, payload);
        return readFrame(in);
    }

    /**
     * Try to shut down gracefully via the {@code shutdown} op; fall back to
     * {@code destroyForcibly} if the worker doesn't exit within 2 s. Safe to
     * call multiple times.
     */
    @Override
    public synchronized void close() {
        if (process == null) return;
        try {
            if (process.isAlive()) {
                try {
                    writeFrame(out, Map.of("op", "shutdown",
                            "rid", UUID.randomUUID().toString()), null);
                    Frame ack = readFrame(in);
                    LOG.info("python worker shutdown-ack: {}", ack.header());
                } catch (IOException e) {
                    LOG.warn("python worker shutdown send failed: {}",
                            e.toString());
                }
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    LOG.warn("python worker did not exit in 2s; killing");
                    process.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeQuietly(in);
        closeQuietly(out);
        in = null;
        out = null;
        process = null;
    }

    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    // ---- IPC framing -------------------------------------------------------

    /** A single decoded frame: JSON header + binary payload (never null). */
    public record Frame(Map<String, Object> header, byte[] payload) {}

    private static void writeFrame(
            DataOutputStream out, Map<String, Object> header, byte[] payload)
            throws IOException {
        byte[] headerBytes = JSON.writeValueAsBytes(header);
        out.writeLong(headerBytes.length);
        out.write(headerBytes);
        long payloadLen = payload == null ? 0L : payload.length;
        out.writeLong(payloadLen);
        if (payload != null && payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    @SuppressWarnings("unchecked")
    private static Frame readFrame(DataInputStream in) throws IOException {
        long headerLen = in.readLong();
        if (headerLen < 0 || headerLen > MAX_HEADER_LEN) {
            throw new IOException("absurd header_len from worker: " + headerLen);
        }
        byte[] headerBytes = in.readNBytes((int) headerLen);
        if (headerBytes.length != headerLen) {
            throw new EOFException("short read on header (got "
                    + headerBytes.length + " of " + headerLen + ")");
        }
        Map<String, Object> header = JSON.readValue(headerBytes, Map.class);
        long payloadLen = in.readLong();
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_LEN) {
            throw new IOException("absurd payload_len from worker: " + payloadLen);
        }
        byte[] payload;
        if (payloadLen == 0) {
            payload = new byte[0];
        } else {
            payload = in.readNBytes((int) payloadLen);
            if (payload.length != payloadLen) {
                throw new EOFException("short read on payload (got "
                        + payload.length + " of " + payloadLen + ")");
            }
        }
        return new Frame(header, payload);
    }

    // ---- stderr → slf4j ----------------------------------------------------

    private void startStderrReader() {
        stderrReader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    LOG.info("[py] {}", line);
                }
            } catch (IOException e) {
                LOG.debug("stderr reader closed: {}", e.toString());
            }
        }, "python-worker-stderr");
        stderrReader.setDaemon(true);
        stderrReader.start();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (IOException ignored) { /* close failures
            during shutdown aren't actionable */ }
    }
}
