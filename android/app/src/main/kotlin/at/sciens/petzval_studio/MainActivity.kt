package at.sciens.petzval_studio

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log

import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

import io.javalin.Javalin

import at.sciens.petzval.Main
import at.sciens.petzval.WorkspaceService

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 9 MainActivity.
 *
 * Starts the petzval-renderer Javalin backend in-process on 127.0.0.1:0
 * (kernel-assigned port). Storage root is the app's
 * context.getExternalFilesDir(null), so workspaces land under
 * /Android/data/at.sciens.petzval_studio/files/PetzvalStudio/workspaces/...
 *
 * Captures the bound port and exposes it via the
 * "at.sciens.petzval_studio/native" MethodChannel under "getBackendPort".
 *
 * Keeps Android-only platform glue: SAF picker, share intent, MediaStore
 * publish of the export, EXIF copy. Everything else (renderer + workspace
 * storage) travels through the in-process HTTP/GraphQL surface, same as
 * the Web and Linux builds.
 */
class MainActivity : FlutterActivity() {

    private companion object {
        const val TAG = "petzval-mainactivity"
        const val CHANNEL = "at.sciens.petzval_studio/native"
        const val REQ_PICK_JPEG = 1001
    }

    private val backendReady = CountDownLatch(1)
    private val boundPort = AtomicInteger(-1)
    private val backendError = AtomicReference<Throwable?>(null)
    private var javalin: Javalin? = null

    private val backendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "petzval-backend").apply { isDaemon = true }
    }

    private var pendingPickResult: MethodChannel.Result? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // JavaCPP's default maxPhysicalBytes is Runtime.maxMemory(), which on
        // Android is the per-process Dalvik/ART heap cap — ~512 MB on most
        // devices, even with largeHeap. JavaCV's Mats live in native (off-heap)
        // memory but JavaCPP still gates them on that ceiling. A typical full-
        // res render (source + working clone + sRGB encode intermediates) for
        // a 24 MP Lumix shot already pushes ~1 GB, so we lift the cap to 4 GB
        // (the Note 20 has 8 GB RAM) and let actual physical RAM be the real
        // limit. Must be set before any JavaCV class loads.
        System.setProperty("org.bytedeco.javacpp.maxphysicalbytes", "4G")
        System.setProperty("org.bytedeco.javacpp.maxbytes", "4G")

        backendExecutor.submit {
            try {
                val storageRoot = Paths.get(
                    getExternalFilesDir(null)?.absolutePath
                        ?: filesDir.absolutePath,
                    "PetzvalStudio", "workspaces"
                )
                val service = WorkspaceService(storageRoot)
                javalin = Main.start(Main.Mode.SIDECAR, 0, null, service)
                val port = javalin!!.port()
                Log.i(TAG, "petzval-renderer ready on 127.0.0.1:$port")
                boundPort.set(port)
            } catch (t: Throwable) {
                Log.e(TAG, "backend failed to start", t)
                backendError.set(t)
            } finally {
                backendReady.countDown()
            }
        }
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        try { javalin?.stop() } catch (_: Throwable) {}
        backendExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getBackendPort" -> handleGetBackendPort(result)
                    "pickJpeg" -> handlePickJpeg(result)
                    "shareExport" -> handleShareExport(call.argument("path"), result)
                    "publishToPictures" -> handlePublishToPictures(
                        call.argument("path"),
                        call.argument("displayName"),
                        result
                    )
                    "copyExifFrom" -> handleCopyExif(
                        call.argument("sourcePath"),
                        call.argument("exportPath"),
                        result
                    )
                    else -> result.notImplemented()
                }
            }
    }

    // ---- backend port ------------------------------------------------------

    private fun handleGetBackendPort(result: MethodChannel.Result) {
        Thread {
            try {
                if (!backendReady.await(20, TimeUnit.SECONDS)) {
                    runOnUiThread { result.error("BACKEND_TIMEOUT", "Backend did not start in 20s", null) }
                    return@Thread
                }
                val err = backendError.get()
                if (err != null) {
                    runOnUiThread { result.error("BACKEND_FAILED", err.message ?: "unknown", null) }
                    return@Thread
                }
                val p = boundPort.get()
                runOnUiThread { result.success(p) }
            } catch (e: InterruptedException) {
                runOnUiThread { result.error("BACKEND_INTERRUPTED", e.message, null) }
            }
        }.apply { isDaemon = true }.start()
    }

    // ---- SAF picker --------------------------------------------------------

    private fun handlePickJpeg(result: MethodChannel.Result) {
        if (pendingPickResult != null) {
            result.error("PICK_BUSY", "another pickJpeg in progress", null)
            return
        }
        pendingPickResult = result
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/jpeg"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_JPEG)
        } catch (e: Throwable) {
            pendingPickResult = null
            result.error("PICK_LAUNCH_FAILED", e.message, null)
        }
    }

    @Deprecated("Activity Result API is preferred but FlutterActivity's surface still uses onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_JPEG) return
        val result = pendingPickResult ?: return
        pendingPickResult = null

        if (resultCode != Activity.RESULT_OK || data == null) {
            result.success(null); return
        }
        val uri = data.data
        if (uri == null) {
            result.success(null); return
        }
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IOException("could not open SAF URI: $uri")
                val name = queryDisplayName(uri) ?: "source.jpg"
                runOnUiThread {
                    result.success(mapOf("jpegBytes" to bytes, "sourceFilename" to name))
                }
            } catch (e: Throwable) {
                runOnUiThread { result.error("PICK_READ_FAILED", e.message, null) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return null
    }

    // ---- share + publish ---------------------------------------------------

    private fun handleShareExport(path: String?, result: MethodChannel.Result) {
        if (path.isNullOrEmpty()) {
            result.error("BAD_ARGS", "shareExport expects 'path'", null); return
        }
        try {
            val file = File(path)
            val uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share export"))
            result.success(null)
        } catch (e: Throwable) {
            result.error("SHARE_FAILED", e.message, null)
        }
    }

    private fun handlePublishToPictures(
        path: String?,
        displayName: String?,
        result: MethodChannel.Result
    ) {
        if (path.isNullOrEmpty()) {
            result.error("BAD_ARGS", "publishToPictures expects 'path'", null); return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            result.success(null); return
        }
        val name = displayName ?: "export.jpg"
        Thread {
            try {
                val resolver = applicationContext.contentResolver
                val pending = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/PetzvalStudio")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pending)
                    ?: throw IOException("MediaStore insert returned null")
                try {
                    resolver.openOutputStream(uri).use { out ->
                        val sink = out ?: throw IOException("openOutputStream returned null")
                        FileInputStream(path).use { src -> src.copyTo(sink) }
                    }
                    val finalize = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, finalize, null, null)
                    val uriStr = uri.toString()
                    runOnUiThread { result.success(uriStr) }
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } catch (e: Throwable) {
                runOnUiThread { result.error("PUBLISH_FAILED", e.message, null) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handleCopyExif(sourcePath: String?, exportPath: String?, result: MethodChannel.Result) {
        if (sourcePath.isNullOrEmpty() || exportPath.isNullOrEmpty()) {
            result.error("BAD_ARGS", "copyExifFrom expects 'sourcePath' and 'exportPath'", null); return
        }
        Thread {
            try {
                val src = ExifInterface(sourcePath)
                val dst = ExifInterface(exportPath)
                for (tag in COPIED_EXIF_TAGS) {
                    val v = src.getAttribute(tag)
                    if (v != null) dst.setAttribute(tag, v)
                }
                dst.setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL.toString()
                )
                dst.saveAttributes()
                runOnUiThread { result.success(null) }
            } catch (e: Throwable) {
                runOnUiThread { result.error("EXIF_COPY_FAILED", e.message, null) }
            }
        }.apply { isDaemon = true }.start()
    }

    private val COPIED_EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
    )
}
