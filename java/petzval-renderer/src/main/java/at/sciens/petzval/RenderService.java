package at.sciens.petzval;

import at.sciens.petzval.render.ModuleRegistry;
import at.sciens.petzval.render.Renderer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.reactivestreams.FlowAdapters;
import org.reactivestreams.Publisher;

import at.sciens.petzval.render.ProgressReporter;

/**
 * Process-wide façade tying together the upload buffer, the per-workspace
 * Renderer instances, and the result cache. Phase 1 uses a single global
 * Renderer instance (one source at a time); Phase 2-on-the-backend will
 * key Renderers by workspace ID.
 *
 * <p>Phase 11.N: {@link #render} no longer blocks the caller. It submits the
 * render onto a single-threaded executor and returns the {@code renderId}
 * immediately, so the GraphQL {@code render} mutation returns at once and the
 * {@code cancel} mutation can reach the in-flight render. Renders are
 * <em>single-flight</em>: a new render supersedes (cancels) the one in flight,
 * matching the Dart side's cancel-then-restart model. {@link #fetchResult}
 * blocks until the render completes — a transitional bridge that keeps the
 * existing synchronous {@code GET /result} client working until the WebSocket
 * {@code renderEvents} subscription lands (later 11.N sub-steps).
 */
public final class RenderService {

    /** Pending uploads, keyed by upload id, value = raw JPEG bytes. */
    private final Map<String, byte[]> uploads = new ConcurrentHashMap<>();

    /** In-flight + completed renders, keyed by renderId. The future completes
     *  when the render finishes (or fails); {@link #fetchResult} awaits it. */
    private final Map<String, CompletableFuture<Renderer.RenderResult>> renders =
            new ConcurrentHashMap<>();

    /** Cancel flags by renderId, held here (not just inside Renderer) so a
     *  supersede can flip a render's flag even before its worker task starts. */
    private final Map<String, AtomicBoolean> cancels = new ConcurrentHashMap<>();

    /** Per-render event channel for the {@code renderEvents} subscription —
     *  progress frames while running, then a terminal frame, then close. */
    private final Map<String, SubmissionPublisher<Object>> eventPubs =
            new ConcurrentHashMap<>();

    /** The most recently-submitted renderId, for single-flight supersede. */
    private volatile String inFlight;

    /** One render at a time (single-flight). Daemon so it never blocks JVM exit. */
    private final ExecutorService renderExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "petzval-render");
        t.setDaemon(true);
        return t;
    });

    /** Single Renderer instance for Phase 1. Workspace-keyed renderers land in Phase 7. */
    private final Renderer renderer = new Renderer(new ModuleRegistry());

    public String registerUpload(byte[] bytes) {
        String id = UUID.randomUUID().toString();
        uploads.put(id, bytes);
        return id;
    }

    /** Removes the upload from the buffer and returns its raw bytes. */
    public byte[] consumeUpload(String uploadId) {
        byte[] bytes = uploads.remove(uploadId);
        if (bytes == null) {
            throw new IllegalArgumentException("unknown jpegUploadId: " + uploadId);
        }
        return bytes;
    }

    public Renderer.LoadResult loadFromUpload(String uploadId) {
        byte[] bytes = consumeUpload(uploadId);
        Renderer.LoadResult r = renderer.loadSource(bytes);
        if (r == null) {
            throw new IllegalStateException("failed to decode JPEG");
        }
        return r;
    }

    public String render(Renderer.RenderRequest req) {
        String id = UUID.randomUUID().toString();
        AtomicBoolean cancel = new AtomicBoolean(false);
        cancels.put(id, cancel);
        CompletableFuture<Renderer.RenderResult> fut = new CompletableFuture<>();
        renders.put(id, fut);
        SubmissionPublisher<Object> events = new SubmissionPublisher<>();
        eventPubs.put(id, events);

        // Single-flight: supersede any render currently in flight by flipping
        // its cancel flag. The superseded render bails at its next module
        // boundary, then the single-thread executor runs this one.
        String prev = inFlight;
        if (prev != null) {
            AtomicBoolean prevCancel = cancels.get(prev);
            if (prevCancel != null) prevCancel.set(true);
        }
        inFlight = id;

        renderExec.submit(() -> {
            Renderer.RenderResult r;
            try {
                // Progress is lossy-OK: offer non-blocking so a slow/absent
                // subscriber never stalls the render thread.
                ProgressReporter overall = frac ->
                        events.offer(progressEvent(id, frac), 0L, TimeUnit.MILLISECONDS, null);
                r = renderer.render(id, req, cancel, overall);
            } catch (Throwable t) {
                r = Renderer.RenderResult.failed(
                        t.getClass().getName() + ": " + t.getMessage());
            } finally {
                cancels.remove(id);
            }
            fut.complete(r);
            // Terminal frame (best-effort to any subscriber), then close. The
            // result bytes are fetched out-of-band via GET /result.
            try {
                events.submit(terminalEvent(id, r));
            } catch (RuntimeException ignored) {
                // submit can be interrupted during shutdown; the GET /result
                // path still delivers the result, so this is non-fatal.
            } finally {
                events.close();
                eventPubs.remove(id);
            }
        });
        return id;
    }

    /** Reactive-streams view of a render's event channel, for the
     *  {@code renderEvents} subscription resolver. Unknown / already-finished
     *  renders get an immediately-complete stream (the client falls back to
     *  GET /result for the bytes). */
    public Publisher<Object> eventPublisher(String renderId) {
        SubmissionPublisher<Object> pub = eventPubs.get(renderId);
        if (pub != null) {
            return FlowAdapters.toPublisher(pub);
        }
        SubmissionPublisher<Object> empty = new SubmissionPublisher<>();
        Publisher<Object> p = FlowAdapters.toPublisher(empty);
        empty.close();
        return p;
    }

    private static Map<String, Object> progressEvent(String id, double frac) {
        double f = frac < 0 ? 0 : (frac > 1 ? 1 : frac);
        Map<String, Object> m = new HashMap<>();
        m.put("renderId", id);
        m.put("phase", "render");
        m.put("done", f);
        m.put("status", "PROGRESS");
        return m;
    }

    private static Map<String, Object> terminalEvent(String id, Renderer.RenderResult r) {
        Map<String, Object> m = new HashMap<>();
        m.put("renderId", id);
        m.put("phase", "done");
        switch (r.status) {
            case OK -> {
                m.put("done", 1.0);
                m.put("status", "COMPLETED");
                Map<String, Object> res = new HashMap<>();
                res.put("width", r.width);
                res.put("height", r.height);
                res.put("bytes", r.jpegBytes != null ? r.jpegBytes.length : 0);
                m.put("result", res);
            }
            case CANCELLED -> m.put("status", "CANCELLED");
            case FAILED -> {
                m.put("status", "FAILED");
                m.put("error", r.error);
            }
        }
        return m;
    }

    public boolean cancel(String renderId) {
        AtomicBoolean flag = cancels.get(renderId);
        if (flag != null) {
            flag.set(true);
            return true;
        }
        // Fall back to the Renderer's own registry (covers the brief window
        // before the executor task populates it).
        return renderer.cancel(renderId);
    }

    /** Blocks until the render completes, then returns and discards its result.
     *  Returns null only for an unknown renderId. */
    public Renderer.RenderResult fetchResult(String renderId) {
        CompletableFuture<Renderer.RenderResult> fut = renders.get(renderId);
        if (fut == null) return null;
        try {
            return fut.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Renderer.RenderResult.failed("interrupted while awaiting render");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return Renderer.RenderResult.failed(cause.toString());
        } finally {
            renders.remove(renderId);
        }
    }

    /** Non-blocking peek: the result if the render is done, else null. */
    public Renderer.RenderResult peekResult(String renderId) {
        CompletableFuture<Renderer.RenderResult> fut = renders.get(renderId);
        if (fut == null || !fut.isDone()) return null;
        return fut.getNow(null);
    }

    /**
     * Convert the raw GraphQL "request" arg into a Renderer.RenderRequest.
     */
    @SuppressWarnings("unchecked")
    public static Renderer.RenderRequest parseRequest(Map<String, Object> requestArg) {
        int targetLongEdge = ((Number) requestArg.get("targetLongEdge")).intValue();
        boolean fullRes = Boolean.TRUE.equals(requestArg.get("fullRes"));
        List<Map<String, Object>> rawModules =
                (List<Map<String, Object>>) requestArg.get("modules");
        java.util.ArrayList<Renderer.ModuleSpec> modules = new java.util.ArrayList<>(rawModules.size());
        for (Map<String, Object> m : rawModules) {
            String id = (String) m.get("id");
            boolean active = Boolean.TRUE.equals(m.get("active"));
            Object paramsObj = m.get("params");
            Map<String, Object> params = paramsObj instanceof Map
                    ? (Map<String, Object>) paramsObj
                    : new HashMap<>();
            modules.add(new Renderer.ModuleSpec(Objects.requireNonNull(id), active, params));
        }
        return new Renderer.RenderRequest(targetLongEdge, fullRes, modules);
    }
}
