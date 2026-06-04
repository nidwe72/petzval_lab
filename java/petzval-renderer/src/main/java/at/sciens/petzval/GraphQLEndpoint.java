package at.sciens.petzval;

import at.sciens.petzval.render.Renderer;
import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.execution.SubscriptionExecutionStrategy;
import graphql.scalars.ExtendedScalars;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.bytedeco.opencv.global.opencv_core;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Wires the GraphQL schema + resolvers into Javalin, plus the paired
 * {@code POST /upload} and {@code GET /result/{renderId}} HTTP endpoints
 * for crossing image bytes across the boundary.
 *
 * <p>Phase 1 keeps the render synchronous (blocks on the calling thread).
 * Phase 5 will introduce async + the subscription transport for progress
 * reporting on slow modules.
 */
public final class GraphQLEndpoint {

    private static final Logger LOG = LoggerFactory.getLogger(GraphQLEndpoint.class);

    private static final String VERSION =
            "petzval-renderer 0.1.0 (javacv " + javacvVersion() + " / opencv " + opencv_core.CV_VERSION + ")";

    private final GraphQL graphQL;
    private final ObjectMapper json = new ObjectMapper();
    private final RenderService service = new RenderService();
    private final WorkspaceService workspaces;

    public GraphQLEndpoint() {
        this(new WorkspaceService());
    }

    public GraphQLEndpoint(WorkspaceService workspaceService) {
        this.workspaces = workspaceService;
        TypeDefinitionRegistry typeRegistry = loadSchema();
        RuntimeWiring wiring = RuntimeWiring.newRuntimeWiring()
                .scalar(ExtendedScalars.Json)
                .type("Query", b -> b
                        .dataFetcher("petzvalVersion", env -> VERSION)
                        .dataFetcher("workspaces", env -> {
                            String sessionId = env.getArgument("sessionId");
                            return workspaces.list(sessionId).stream().map(this::workspaceMap).toList();
                        })
                        .dataFetcher("workspaceRecipe", env -> {
                            String sessionId = env.getArgument("sessionId");
                            String id = env.getArgument("id");
                            return workspaces.openRecipe(sessionId, id);
                        }))
                .type("Mutation", b -> b
                        .dataFetcher("loadSource", env -> {
                            String uploadId = env.getArgument("jpegUploadId");
                            Renderer.LoadResult r = service.loadFromUpload(uploadId);
                            return Map.of("width", r.width, "height", r.height);
                        })
                        .dataFetcher("render", env -> {
                            Map<String, Object> requestArg = env.getArgument("request");
                            Renderer.RenderRequest req = RenderService.parseRequest(requestArg);
                            return service.render(req);
                        })
                        .dataFetcher("cancel", env -> {
                            String renderId = env.getArgument("renderId");
                            return service.cancel(renderId);
                        })
                        .dataFetcher("createWorkspace", env -> {
                            String sessionId = env.getArgument("sessionId");
                            String uploadId = env.getArgument("jpegUploadId");
                            String filename = env.getArgument("sourceFilename");
                            byte[] bytes = service.consumeUpload(uploadId);
                            WorkspaceService.WorkspaceSummary s =
                                    workspaces.create(sessionId, bytes, filename);
                            return workspaceMap(s);
                        })
                        .dataFetcher("saveRecipe", env -> {
                            workspaces.saveRecipe(
                                    env.getArgument("sessionId"),
                                    env.getArgument("id"),
                                    env.getArgument("recipeJson"));
                            return true;
                        })
                        .dataFetcher("saveThumbnail", env -> {
                            workspaces.saveThumbnail(
                                    env.getArgument("sessionId"),
                                    env.getArgument("id"),
                                    env.getArgument("stackJson"));
                            return true;
                        })
                        .dataFetcher("deleteWorkspace", env -> {
                            workspaces.delete(
                                    env.getArgument("sessionId"),
                                    env.getArgument("id"));
                            return true;
                        })
                        .dataFetcher("exportWorkspace", env -> {
                            workspaces.exportFullRes(
                                    env.getArgument("sessionId"),
                                    env.getArgument("id"),
                                    env.getArgument("stackJson"));
                            return true;
                        }))
                .type("Subscription", b -> b
                        // Phase 11.N: progress + terminal events for a render,
                        // pushed over the /graphql-ws WebSocket. Resolver returns
                        // the per-render reactive-streams Publisher.
                        .dataFetcher("renderEvents", env -> {
                            String renderId = env.getArgument("renderId");
                            return service.eventPublisher(renderId);
                        }))
                .build();
        GraphQLSchema schema = new SchemaGenerator()
                .makeExecutableSchema(typeRegistry, wiring);
        // Subscriptions REQUIRE the SubscriptionExecutionStrategy — the
        // default (AsyncExecutionStrategy) does not return a Publisher from
        // getData(), so renderEvents would never stream (Phase 11.N).
        this.graphQL = GraphQL.newGraphQL(schema)
                .subscriptionExecutionStrategy(new SubscriptionExecutionStrategy())
                .build();
    }

    public void register(Javalin app) {
        app.post("/graphql", this::handle);
        app.get("/graphql", this::handle); // GraphiQL exploration only; v1 doesn't ship it.
        app.post("/upload", this::handleUpload);
        app.get("/result/{renderId}", this::handleResult);
        // Workspace binary files. The {file} path param is a fixed enum
        // (source.jpg / thumbnail.jpg / export.jpg) for ID-traversal safety.
        app.get("/workspace/{sessionId}/{id}/{file}", this::handleWorkspaceFile);
        // Phase 11.N: render-progress subscription over WebSocket
        // (graphql-transport-ws message shape; plain WS, no subprotocol
        // negotiation since we control both ends).
        GraphQLWsHandler wsHandler = new GraphQLWsHandler(graphQL, json);
        app.ws("/graphql-ws", wsHandler::configure);
    }

    private Map<String, Object> workspaceMap(WorkspaceService.WorkspaceSummary s) {
        return Map.of(
                "id", s.id,
                "sourceFilename", s.sourceFilename,
                "modifiedAt", s.modifiedAt,
                "hasThumbnail", s.hasThumbnail);
    }

    private void handleWorkspaceFile(Context ctx) {
        String file = ctx.pathParam("file");
        if (!file.equals("source.jpg") && !file.equals("thumbnail.jpg")
                && !file.equals("export.jpg")) {
            ctx.status(HttpStatus.NOT_FOUND).result("not found");
            return;
        }
        try {
            String sessionId = ctx.pathParam("sessionId");
            String id = ctx.pathParam("id");
            byte[] bytes = switch (file) {
                case "source.jpg" -> workspaces.readSource(sessionId, id);
                case "thumbnail.jpg" -> workspaces.readThumbnail(sessionId, id);
                case "export.jpg" -> workspaces.readExport(sessionId, id);
                default -> null;
            };
            if (bytes == null) {
                ctx.status(HttpStatus.NOT_FOUND).result("not found");
                return;
            }
            ctx.contentType("image/jpeg");
            // Browser-download hint for export.jpg.
            if (file.equals("export.jpg")) {
                ctx.header("Content-Disposition",
                        "attachment; filename=\"export.jpg\"");
            }
            ctx.result(bytes);
        } catch (Exception e) {
            LOG.warn("workspace file {}: {}", file, e.toString());
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).result(e.getMessage());
        }
    }

    private void handleUpload(Context ctx) {
        byte[] bytes = ctx.bodyAsBytes();
        if (bytes.length == 0) {
            ctx.status(HttpStatus.BAD_REQUEST).result("empty body");
            return;
        }
        String uploadId = service.registerUpload(bytes);
        ctx.contentType("application/json");
        ctx.result("{\"uploadId\":\"" + uploadId + "\"}");
    }

    private void handleResult(Context ctx) {
        String renderId = ctx.pathParam("renderId");
        Renderer.RenderResult r = service.fetchResult(renderId);
        if (r == null) {
            ctx.status(HttpStatus.NOT_FOUND).result("no result for renderId=" + renderId);
            return;
        }
        switch (r.status) {
            case OK:
                ctx.contentType("image/jpeg");
                ctx.header("X-Petzval-Width", String.valueOf(r.width));
                ctx.header("X-Petzval-Height", String.valueOf(r.height));
                ctx.result(r.jpegBytes);
                break;
            case CANCELLED:
                ctx.status(HttpStatus.GONE).result("cancelled");
                break;
            case FAILED:
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).result(r.error);
                break;
        }
    }

    private void handle(Context ctx) throws Exception {
        Map<String, Object> body = json.readValue(ctx.bodyAsBytes(), Map.class);
        String query = (String) body.get("query");
        @SuppressWarnings("unchecked")
        Map<String, Object> variables = (Map<String, Object>) body.getOrDefault("variables", Map.of());
        String operationName = (String) body.get("operationName");

        ExecutionInput input = ExecutionInput.newExecutionInput()
                .query(query)
                .variables(variables)
                .operationName(operationName)
                .build();

        ExecutionResult result = graphQL.execute(input);
        ctx.contentType("application/json");
        ctx.result(json.writeValueAsBytes(result.toSpecification()));
    }

    private static TypeDefinitionRegistry loadSchema() {
        try (InputStream in = GraphQLEndpoint.class.getResourceAsStream("/schema.graphqls")) {
            if (in == null) {
                throw new IllegalStateException("schema.graphqls missing from classpath");
            }
            String sdl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return new SchemaParser().parse(sdl);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load schema.graphqls", e);
        }
    }

    private static String javacvVersion() {
        // Stamped by JavaCV's build; the constant is reachable from any
        // JavaCV-loaded class. We use a small, always-present one.
        try {
            return org.bytedeco.javacv.Frame.class.getPackage().getImplementationVersion() != null
                    ? org.bytedeco.javacv.Frame.class.getPackage().getImplementationVersion()
                    : "unknown";
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
