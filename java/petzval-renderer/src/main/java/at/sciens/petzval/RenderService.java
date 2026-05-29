package at.sciens.petzval;

import at.sciens.petzval.render.ModuleRegistry;
import at.sciens.petzval.render.Renderer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide façade tying together the upload buffer, the per-workspace
 * Renderer instances, and the result cache. Phase 1 uses a single global
 * Renderer instance (one source at a time); Phase 2-on-the-backend will
 * key Renderers by workspace ID.
 */
public final class RenderService {

    /** Pending uploads, keyed by upload id, value = raw JPEG bytes. */
    private final Map<String, byte[]> uploads = new ConcurrentHashMap<>();

    /** Completed render results, keyed by renderId, until the client fetches them. */
    private final Map<String, Renderer.RenderResult> results = new ConcurrentHashMap<>();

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
        Renderer.RenderResult result = renderer.render(id, req, cancel);
        results.put(id, result);
        return id;
    }

    public boolean cancel(String renderId) {
        return renderer.cancel(renderId);
    }

    public Renderer.RenderResult fetchResult(String renderId) {
        return results.remove(renderId);
    }

    public Renderer.RenderResult peekResult(String renderId) {
        return results.get(renderId);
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
