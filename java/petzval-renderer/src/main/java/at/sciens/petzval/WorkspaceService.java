package at.sciens.petzval;

import at.sciens.petzval.render.ModuleRegistry;
import at.sciens.petzval.render.Renderer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Per-session workspace storage on the backend host. Mirrors the layout that
 * {@code LinuxWorkspaceImpl} produces locally, but keyed by browser session id
 * (each browser/tab generates its own id and stashes it in localStorage).
 *
 * <p>Storage root: {@code $XDG_DATA_HOME/PetzvalStudio/workspaces/<sessionId>/<workspaceId>/}
 *  (defaults to {@code ~/.local/share/...}). Internal structure per workspace:
 * <pre>
 *   source.jpg
 *   recipe.json
 *   export.jpg     (after export)
 *   thumbnail.jpg
 * </pre>
 */
public final class WorkspaceService {

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceService.class);

    private static final int THUMBNAIL_LONG_EDGE = 256;
    private static final int EXPORT_JPEG_QUALITY = 95;
    private static final DateTimeFormatter ID_TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss").withZone(ZoneOffset.UTC);

    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom rng = new SecureRandom();

    /** One Renderer per session — keeps each browser's loaded source independent. */
    private final Map<String, Renderer> renderersBySession = new HashMap<>();

    /** Storage root; configured by the host (Linux: XDG_DATA_HOME; Android:
     *  context.getExternalFilesDir(null); Web: same as Linux on the server). */
    private final Path workspacesRoot;

    /** Default zero-arg ctor — resolves from $XDG_DATA_HOME or ~/.local/share/. */
    public WorkspaceService() {
        this(defaultRoot());
    }

    /** Explicit-root ctor — Android passes its app-private external-files dir. */
    public WorkspaceService(Path root) {
        this.workspacesRoot = root;
        LOG.info("WorkspaceService root: {}", workspacesRoot);
    }

    private static Path defaultRoot() {
        String xdg = System.getenv("XDG_DATA_HOME");
        Path base = (xdg != null && !xdg.isEmpty())
                ? Paths.get(xdg)
                : Paths.get(System.getProperty("user.home"), ".local", "share");
        return base.resolve("PetzvalStudio").resolve("workspaces");
    }

    // ---- Public Renderer accessor (shared with the render endpoint) ---------

    public synchronized Renderer rendererFor(String sessionId) {
        return renderersBySession.computeIfAbsent(
                sessionId, k -> new Renderer(new ModuleRegistry()));
    }

    // ---- Path helpers -------------------------------------------------------

    private Path sessionDir(String sessionId) {
        return workspacesRoot.resolve(sanitizeId(sessionId));
    }

    public Path workspaceDir(String sessionId, String workspaceId) {
        return sessionDir(sessionId).resolve(sanitizeId(workspaceId));
    }

    /** Strict id sanitiser — prevents path traversal via ../ etc. */
    private static String sanitizeId(String id) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("id must be non-empty");
        }
        if (!id.matches("[A-Za-z0-9_\\-]+")) {
            throw new IllegalArgumentException("id contains invalid characters: " + id);
        }
        return id;
    }

    // ---- list ---------------------------------------------------------------

    public List<WorkspaceSummary> list(String sessionId) throws IOException {
        Path dir = sessionDir(sessionId);
        if (!Files.exists(dir)) return List.of();
        List<WorkspaceSummary> result = new ArrayList<>();
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                if (!Files.isDirectory(entry)) continue;
                String id = entry.getFileName().toString();
                try {
                    WorkspaceSummary s = readSummary(sessionId, id, entry);
                    if (s != null) result.add(s);
                } catch (Exception e) {
                    LOG.warn("Skipping unreadable workspace {}: {}", id, e.toString());
                }
            }
        }
        result.sort(Comparator.comparing((WorkspaceSummary s) -> s.modifiedAt).reversed());
        return result;
    }

    private WorkspaceSummary readSummary(String sessionId, String id, Path dir)
            throws IOException {
        Path recipeFile = dir.resolve("recipe.json");
        if (!Files.exists(recipeFile)) return null;
        JsonNode root = json.readTree(Files.readAllBytes(recipeFile));
        String sourceFilename = root.has("sourceFilename")
                ? root.get("sourceFilename").asText() : "source.jpg";
        String modifiedAt = root.has("modifiedAt")
                ? root.get("modifiedAt").asText() : Instant.now().toString();
        boolean hasThumb = Files.exists(dir.resolve("thumbnail.jpg"));
        return new WorkspaceSummary(id, sourceFilename, modifiedAt, hasThumb);
    }

    // ---- create -------------------------------------------------------------

    public WorkspaceSummary create(String sessionId, byte[] jpegBytes, String sourceFilename)
            throws IOException {
        Instant now = Instant.now();
        String id = newId(now);
        Path dir = workspaceDir(sessionId, id);
        Files.createDirectories(dir);

        Files.write(dir.resolve("source.jpg"), jpegBytes);

        ObjectNode recipe = json.createObjectNode();
        recipe.put("version", 1);
        recipe.put("sourceFilename", sourceFilename);
        String nowIso = now.toString();
        recipe.put("createdAt", nowIso);
        recipe.put("modifiedAt", nowIso);
        // SPEC §6.2.1: every module ships powered OFF; a freshly opened image
        // is shown untouched and the user powers on what they want. The module
        // `active` flag is the single enable axis (the per-module internal
        // `enabled`/strength bypasses still exist but are no longer how the
        // user disables a module).
        recipe.set("modules", json.createArrayNode()
                .add(moduleNode("ca", false))
                .add(moduleNode("deblur", false))
                .add(moduleNode("sharpen", false))
                .add(moduleNode("bw", false)));
        Files.write(dir.resolve("recipe.json"), json.writeValueAsBytes(recipe));

        // Best-effort initial thumbnail.
        try {
            writeThumbnail(sessionId, id, jpegBytes);
        } catch (Exception e) {
            LOG.warn("Initial thumbnail failed for {}: {}", id, e.toString());
        }

        return new WorkspaceSummary(id, sourceFilename, nowIso, true);
    }

    private ObjectNode moduleNode(String id, boolean active) {
        ObjectNode n = json.createObjectNode();
        n.put("id", id);
        n.put("active", active);
        n.set("params", json.createObjectNode());
        return n;
    }

    private String newId(Instant now) {
        String ts = ID_TS_FORMAT.format(now);
        byte[] hash = new byte[3];
        rng.nextBytes(hash);
        StringBuilder hex = new StringBuilder(6);
        for (byte b : hash) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return ts + "_" + hex;
    }

    // ---- open + save --------------------------------------------------------

    public String openRecipe(String sessionId, String workspaceId) throws IOException {
        Path recipe = workspaceDir(sessionId, workspaceId).resolve("recipe.json");
        if (!Files.exists(recipe)) {
            throw new IOException("recipe.json not found for " + workspaceId);
        }
        return Files.readString(recipe);
    }

    public void saveRecipe(String sessionId, String workspaceId, String recipeJson)
            throws IOException {
        JsonNode parsed = json.readTree(recipeJson);
        if (!parsed.isObject()) {
            throw new IOException("recipe must be a JSON object");
        }
        ObjectNode mutable = (ObjectNode) parsed;
        mutable.put("modifiedAt", Instant.now().toString());

        Path dir = workspaceDir(sessionId, workspaceId);
        Path tmp = dir.resolve("recipe.json.tmp");
        Files.write(tmp, json.writeValueAsBytes(mutable));
        Files.move(tmp, dir.resolve("recipe.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    // ---- source bytes accessors --------------------------------------------

    public byte[] readSource(String sessionId, String workspaceId) throws IOException {
        Path src = workspaceDir(sessionId, workspaceId).resolve("source.jpg");
        if (!Files.exists(src)) {
            throw new IOException("source.jpg missing for " + workspaceId);
        }
        return Files.readAllBytes(src);
    }

    public byte[] readThumbnail(String sessionId, String workspaceId) throws IOException {
        Path p = workspaceDir(sessionId, workspaceId).resolve("thumbnail.jpg");
        if (!Files.exists(p)) return null;
        return Files.readAllBytes(p);
    }

    public byte[] readExport(String sessionId, String workspaceId) throws IOException {
        Path p = workspaceDir(sessionId, workspaceId).resolve("export.jpg");
        if (!Files.exists(p)) return null;
        return Files.readAllBytes(p);
    }

    // ---- thumbnail + export -------------------------------------------------

    public void saveThumbnail(String sessionId, String workspaceId, String stackJson)
            throws IOException {
        byte[] source = readSource(sessionId, workspaceId);
        writeThumbnail(sessionId, workspaceId, source);
    }

    private void writeThumbnail(String sessionId, String workspaceId, byte[] sourceBytes)
            throws IOException {
        Renderer r = rendererFor(sessionId);
        Renderer.LoadResult load = r.loadSource(sourceBytes);
        if (load == null) {
            throw new IOException("thumbnail: source decode failed");
        }
        Map<String, Object> req = Map.of(
                "targetLongEdge", THUMBNAIL_LONG_EDGE,
                "fullRes", false,
                "modules", List.of(Map.of("id", "passthrough", "active", true, "params", Map.of())));
        Renderer.RenderRequest parsed = RenderService.parseRequest(req);
        Renderer.RenderResult result = r.render(
                UUID.randomUUID().toString(), parsed, new AtomicBoolean(false));
        if (result.status != Renderer.RenderResult.Status.OK) {
            throw new IOException("thumbnail: render failed: " + result.status);
        }
        Path dir = workspaceDir(sessionId, workspaceId);
        Path tmp = dir.resolve("thumbnail.jpg.tmp");
        Files.write(tmp, result.jpegBytes);
        Files.move(tmp, dir.resolve("thumbnail.jpg"), StandardCopyOption.REPLACE_EXISTING);
    }

    public void exportFullRes(String sessionId, String workspaceId, String stackJson)
            throws IOException {
        byte[] source = readSource(sessionId, workspaceId);
        Renderer r = rendererFor(sessionId);
        Renderer.LoadResult load = r.loadSource(source);
        if (load == null) {
            throw new IOException("export: source decode failed");
        }

        JsonNode stack = json.readTree(stackJson);
        JsonNode modules = stack.has("modules") ? stack.get("modules") : json.createArrayNode();
        Map<String, Object> req = Map.of(
                "targetLongEdge", 0,
                "fullRes", true,
                "modules", json.convertValue(modules, List.class));
        Renderer.RenderRequest parsed = RenderService.parseRequest(req);
        Renderer.RenderResult result = r.render(
                UUID.randomUUID().toString(), parsed, new AtomicBoolean(false));
        if (result.status != Renderer.RenderResult.Status.OK) {
            throw new IOException("export: render failed: " + result.status);
        }
        Path dir = workspaceDir(sessionId, workspaceId);
        Path tmp = dir.resolve("export.jpg.tmp");
        Files.write(tmp, result.jpegBytes);
        Files.move(tmp, dir.resolve("export.jpg"), StandardCopyOption.REPLACE_EXISTING);
    }

    // ---- delete -------------------------------------------------------------

    public void delete(String sessionId, String workspaceId) throws IOException {
        Path dir = workspaceDir(sessionId, workspaceId);
        if (!Files.exists(dir)) return;
        // Recursive delete.
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException e) { LOG.warn("delete {}: {}", p, e.toString()); }
            });
        }
    }

    // ---- Value type ---------------------------------------------------------

    public static final class WorkspaceSummary {
        public final String id;
        public final String sourceFilename;
        public final String modifiedAt;  // ISO-8601 string
        public final boolean hasThumbnail;

        public WorkspaceSummary(String id, String sourceFilename,
                                String modifiedAt, boolean hasThumbnail) {
            this.id = id;
            this.sourceFilename = sourceFilename;
            this.modifiedAt = modifiedAt;
            this.hasThumbnail = hasThumbnail;
        }
    }
}
