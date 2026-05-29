package at.sciens.petzval;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Petzval Studio renderer — backend entry point.
 *
 * <p>One process; three deployment modes:
 * <ul>
 *   <li><b>sidecar</b> (Linux desktop): started by the AppRun script before
 *       Flutter. Listens on a kernel-assigned port (<code>--port 0</code>).
 *       Prints <code>READY port=N</code> to stdout so the launcher can read
 *       the port back. Default mode.</li>
 *   <li><b>server</b> (Web app, Phase 7): started by the user.
 *       Listens on a user-chosen port (e.g. <code>--port 8080</code>).
 *       Will also serve the Flutter Web bundle out of the same Javalin
 *       process — wired in Phase 7.</li>
 *   <li><b>in-process</b> (Android, Phase 9): {@link #start(int)} is called
 *       from MainActivity instead of from a CLI entry point.</li>
 * </ul>
 */
public final class Main {

    private static final Logger LOG;

    static {
        // Setup must run BEFORE the slf4j-simple binding initialises any logger.
        // The static initialiser on the LoggerFactory triggers the simple
        // binding's first read of its system properties, so we set them all
        // here and assign LOG only after.
        setupLogging();
        LOG = LoggerFactory.getLogger(Main.class);
    }

    public static void main(String[] args) {
        Mode mode = parseMode(args);
        int port = parsePort(args);
        String webBundleDir = parseWebBundleDir(args);

        Javalin app = start(mode, port, webBundleDir);
        int boundPort = app.port();

        if (mode == Mode.SIDECAR) {
            // AppRun launcher reads this line to discover the port. The flush
            // is essential — without it bash's `grep` on the log may not see
            // it for a while.
            System.out.println("READY port=" + boundPort);
            System.out.flush();
            LOG.info("petzval-renderer sidecar listening on http://127.0.0.1:{}",
                    boundPort);
        } else {
            LOG.info("petzval-renderer SERVER listening on 0.0.0.0:{}{}",
                    boundPort,
                    webBundleDir != null ? " (serving web bundle from " + webBundleDir + ")" : "");
        }
    }

    /** Returns a started Javalin instance configured for the given mode. */
    public static Javalin start(Mode mode, int requestedPort, String webBundleDir) {
        return start(mode, requestedPort, webBundleDir, new WorkspaceService());
    }

    /** Full constructor used by the Android entry point (MainActivity) so we
     *  can inject a WorkspaceService rooted at the Android app's
     *  context.getExternalFilesDir() instead of the JVM's user.home. */
    public static Javalin start(Mode mode, int requestedPort, String webBundleDir,
                                WorkspaceService workspaceService) {
        final String bindHost = (mode == Mode.SERVER) ? "0.0.0.0" : "127.0.0.1";
        Javalin app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            cfg.jetty.defaultHost = bindHost;
            // Default body limit is 1 MB; cameras routinely emit JPEGs in the
            // 5–25 MB range. Lift to 200 MB so the user can upload anything
            // a Lumix S5 produces (and panoramic source bundles later).
            cfg.http.maxRequestSize = 200L * 1024 * 1024;
            if (mode == Mode.SERVER && webBundleDir != null) {
                // Serve the Flutter Web bundle as static files. The bundle
                // path is the directory containing index.html + main.dart.js
                // (typically build/web after `flutter build web`).
                cfg.staticFiles.add(staticCfg -> {
                    staticCfg.directory = webBundleDir;
                    staticCfg.location = io.javalin.http.staticfiles.Location.EXTERNAL;
                });
            }
        });
        app.get("/health", ctx -> ctx.result("ok"));
        new GraphQLEndpoint(workspaceService).register(app);
        // Make OpenCV use all available cores. JavaCV's prebuilt OpenCV on
        // Android in particular has been observed to default to 1 thread,
        // which makes LapSRN inference 8× slower than necessary on the
        // octa-core Note 20. Setting threads explicitly is harmless on
        // Linux (TBB / OpenMP already pick a sane default there).
        int cores = Runtime.getRuntime().availableProcessors();
        org.bytedeco.opencv.global.opencv_core.setNumThreads(cores);
        LOG.info("OpenCV threads: requested={}, applied={}",
                cores,
                org.bytedeco.opencv.global.opencv_core.getNumThreads());
        app.start(requestedPort);
        return app;
    }

    /** Back-compat wrapper. */
    public static Javalin start(int requestedPort) {
        return start(Mode.SIDECAR, requestedPort, null);
    }

    public enum Mode { SIDECAR, SERVER }

    private static Mode parseMode(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--mode".equals(args[i]) && i + 1 < args.length) {
                String v = args[i + 1].toUpperCase();
                try {
                    return Mode.valueOf(v);
                } catch (IllegalArgumentException e) {
                    System.err.println("Invalid --mode value: " + args[i + 1]
                            + " (expected sidecar or server)");
                    System.exit(2);
                }
            }
        }
        return Mode.SIDECAR;
    }

    private static String parseWebBundleDir(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--web-bundle".equals(args[i]) && i + 1 < args.length) {
                return args[i + 1];
            }
        }
        return null;
    }

    /**
     * Directs slf4j-simple output to {@code $XDG_STATE_HOME/PetzvalStudio/renderer.log}
     * (defaulting to {@code ~/.local/state/...}). Rotates the file at startup:
     * the previous renderer.log becomes renderer.log.1, .1 → .2, .2 → .3, .3 dropped.
     * No per-write rotation — the log can grow during one run, but each fresh
     * boot starts a clean file with up to three previous runs kept.
     */
    private static void setupLogging() {
        try {
            String stateDir = System.getenv("XDG_STATE_HOME");
            if (stateDir == null || stateDir.isEmpty()) {
                stateDir = System.getProperty("user.home") + "/.local/state";
            }
            Path logDir = Path.of(stateDir, "PetzvalStudio");
            Files.createDirectories(logDir);
            Path current = logDir.resolve("renderer.log");
            rotateLogs(current);
            // slf4j-simple writes to System.err by default; "System.out" or
            // a file path are the other options. Use a file path.
            System.setProperty("org.slf4j.simpleLogger.logFile", current.toString());
            System.setProperty("org.slf4j.simpleLogger.showDateTime", "true");
            System.setProperty("org.slf4j.simpleLogger.dateTimeFormat",
                    "yyyy-MM-dd HH:mm:ss.SSS");
            System.setProperty("org.slf4j.simpleLogger.showThreadName", "true");
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "info");
        } catch (Exception e) {
            // Logging-setup failure isn't fatal — slf4j-simple falls back to
            // stderr if its logFile property isn't valid, which is still
            // useful (visible in AppRun's captured-stderr log).
            System.err.println("petzval: log setup failed: " + e);
        }
    }

    private static void rotateLogs(Path current) throws IOException {
        Path one = current.resolveSibling("renderer.log.1");
        Path two = current.resolveSibling("renderer.log.2");
        Path three = current.resolveSibling("renderer.log.3");
        if (Files.exists(three)) Files.delete(three);
        if (Files.exists(two)) Files.move(two, three, StandardCopyOption.REPLACE_EXISTING);
        if (Files.exists(one)) Files.move(one, two, StandardCopyOption.REPLACE_EXISTING);
        if (Files.exists(current)) Files.move(current, one, StandardCopyOption.REPLACE_EXISTING);
    }

    private static int parsePort(String[] args) {
        int port = 0;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                try {
                    port = Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException e) {
                    System.err.println("Invalid --port value: " + args[i + 1]);
                    System.exit(2);
                }
                i++;
            }
        }
        return port;
    }

    private Main() {}
}
