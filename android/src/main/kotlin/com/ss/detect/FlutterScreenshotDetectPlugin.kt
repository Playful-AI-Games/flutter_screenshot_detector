
package com.ss.detect

import android.app.Activity
import android.content.ContentResolver
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel

class FlutterScreenshotDetectPlugin: FlutterPlugin, EventChannel.StreamHandler, ActivityAware {
    private var contentResolver: ContentResolver? = null
    private var eventSink: EventChannel.EventSink? = null
    private var screenshotObserver: ContentObserver? = null
    private lateinit var channel: EventChannel
    private var activity: Activity? = null
    private var screenCaptureCallback: Activity.ScreenCaptureCallback? = null
    private var isListening = false

    companion object {
        private const val TAG = "ScreenshotDetect"
    }

    override fun onAttachedToEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        contentResolver = binding.applicationContext.contentResolver
        channel = EventChannel(binding.binaryMessenger, "com.ss.detect/events")
        channel.setStreamHandler(this)
        Log.d(TAG, "Plugin attached to engine")
    }

    override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setStreamHandler(null)
        contentResolver = null
        screenshotObserver = null
        unregisterScreenCaptureCallback()
        Log.d(TAG, "Plugin detached from engine")
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        Log.d(TAG, "Attached to activity: ${activity?.javaClass?.simpleName}")
        // Only register callback if already listening (eventSink is set)
        if (isListening) {
            registerScreenCaptureCallback()
        }
    }

    override fun onDetachedFromActivity() {
        unregisterScreenCaptureCallback()
        activity = null
        Log.d(TAG, "Detached from activity")
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
        Log.d(TAG, "Reattached to activity for config changes")
        if (isListening) {
            registerScreenCaptureCallback()
        }
    }

    override fun onDetachedFromActivityForConfigChanges() {
        unregisterScreenCaptureCallback()
        activity = null
        Log.d(TAG, "Detached from activity for config changes")
    }

    private fun registerScreenCaptureCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.d(TAG, "Android 14+ detected (API ${Build.VERSION.SDK_INT}), registering ScreenCaptureCallback")

            // Capture to local variables to prevent race conditions
            val currentActivity = activity
            val currentEventSink = eventSink

            if (currentActivity == null) {
                Log.w(TAG, "Cannot register ScreenCaptureCallback: activity is null")
                return
            }

            if (currentEventSink == null) {
                Log.w(TAG, "Cannot register ScreenCaptureCallback: eventSink is null")
                return
            }

            // Unregister existing callback first
            unregisterScreenCaptureCallback()

            try {
                screenCaptureCallback = Activity.ScreenCaptureCallback {
                    Log.d(TAG, "ScreenCaptureCallback triggered!")
                    eventSink?.success(mapOf(
                        "method" to "screen_capture_callback",
                        "timestamp" to System.currentTimeMillis()
                    ))
                }

                currentActivity.registerScreenCaptureCallback(
                    currentActivity.mainExecutor,
                    screenCaptureCallback!!
                )
                Log.d(TAG, "ScreenCaptureCallback registered successfully")
            } catch (e: Exception) {
                Log.e(TAG, "Error registering ScreenCaptureCallback", e)
            }
        } else {
            Log.d(TAG, "Android < 14 (API ${Build.VERSION.SDK_INT}), using ContentObserver only")
        }
    }

    private fun unregisterScreenCaptureCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && screenCaptureCallback != null) {
            try {
                activity?.unregisterScreenCaptureCallback(screenCaptureCallback!!)
                Log.d(TAG, "ScreenCaptureCallback unregistered")
            } catch (e: Exception) {
                Log.e(TAG, "Error unregistering ScreenCaptureCallback", e)
            }
            screenCaptureCallback = null
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        Log.d(TAG, "onListen called, setting up screenshot detection")
        eventSink = events
        isListening = true

        // Set up content observer (works on all Android versions as fallback)
        screenshotObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                uri?.let {
                    Log.d(TAG, "ContentObserver onChange: $it")
                    val (isScreenshot, emitAnyway) = checkScreenshotUri(it)
                    if (isScreenshot || emitAnyway) {
                        val method = if (isScreenshot) "content_observer" else "content_observer_unverified"
                        Log.d(TAG, "Sending screenshot event to Flutter (method=$method, verified=$isScreenshot)")
                        eventSink?.success(mapOf(
                            "method" to method,
                            "timestamp" to System.currentTimeMillis(),
                            "path" to it.toString(),
                            "verified" to isScreenshot
                        ))
                    }
                }
            }
        }

        contentResolver?.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            screenshotObserver!!
        )
        Log.d(TAG, "ContentObserver registered")

        // Register screen capture callback for Android 14+
        // This is called AFTER eventSink is set, so the callback will work
        registerScreenCaptureCallback()
    }

    override fun onCancel(arguments: Any?) {
        Log.d(TAG, "onCancel called, cleaning up")
        isListening = false
        screenshotObserver?.let {
            contentResolver?.unregisterContentObserver(it)
        }
        unregisterScreenCaptureCallback()
        eventSink = null
        screenshotObserver = null
    }

    /**
     * Check if a content URI represents a screenshot by querying MediaStore for the
     * actual file path/display name and checking for screenshot indicators.
     *
     * On Android, screenshots are typically saved to paths containing "screenshot"
     * (e.g., /Pictures/Screenshots/, DCIM/Screenshots/, or filenames like Screenshot_*.png)
     *
     * Returns a Pair of (isScreenshot, shouldEmitAnyway) where:
     * - isScreenshot: true if we confirmed it's a screenshot
     * - shouldEmitAnyway: true if we couldn't query (permission issue) and should emit
     *   as a potential screenshot for analytics purposes
     */
    private fun checkScreenshotUri(uri: Uri): Pair<Boolean, Boolean> {
        val resolver = contentResolver ?: run {
            Log.w(TAG, "ContentResolver is null, cannot query URI")
            return Pair(false, true) // Can't query, emit anyway
        }

        // Columns to query - try both DATA (file path) and DISPLAY_NAME (filename)
        val projection = arrayOf(
            MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH
        )

        var cursor: Cursor? = null
        try {
            cursor = resolver.query(uri, projection, null, null, null)

            if (cursor == null) {
                Log.w(TAG, "Query returned null cursor for URI: $uri - likely permission issue, emitting anyway")
                return Pair(false, true) // Permission issue, emit anyway
            }

            if (!cursor.moveToFirst()) {
                Log.w(TAG, "Cursor is empty for URI: $uri - likely permission issue, emitting anyway")
                return Pair(false, true) // Permission issue, emit anyway
            }

            // Get all values for debugging
            val dataIndex = cursor.getColumnIndex(MediaStore.Images.Media.DATA)
            val displayNameIndex = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val relativePathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)

            val filePath = if (dataIndex >= 0) cursor.getString(dataIndex) else null
            val displayName = if (displayNameIndex >= 0) cursor.getString(displayNameIndex) else null
            val relativePath = if (relativePathIndex >= 0) cursor.getString(relativePathIndex) else null

            Log.d(TAG, "MediaStore query results - DATA: $filePath, DISPLAY_NAME: $displayName, RELATIVE_PATH: $relativePath")

            // Check file path (DATA column)
            if (filePath != null && containsScreenshotIndicator(filePath)) {
                Log.d(TAG, "Screenshot detected via DATA path: $filePath")
                return Pair(true, false)
            }

            // Check display name (filename)
            if (displayName != null && containsScreenshotIndicator(displayName)) {
                Log.d(TAG, "Screenshot detected via display name: $displayName")
                return Pair(true, false)
            }

            // Check relative path (Android 10+)
            if (relativePath != null && containsScreenshotIndicator(relativePath)) {
                Log.d(TAG, "Screenshot detected via relative path: $relativePath")
                return Pair(true, false)
            }

            Log.d(TAG, "Not a screenshot - no 'screenshot' indicator found in paths")
            return Pair(false, false)

        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException querying MediaStore (missing READ_MEDIA_IMAGES permission?), emitting anyway", e)
            return Pair(false, true) // Permission issue, emit anyway
        } catch (e: Exception) {
            Log.e(TAG, "Error querying MediaStore for URI: $uri", e)
            return Pair(false, false)
        } finally {
            cursor?.close()
        }
    }

    /**
     * Check if a path/filename string contains common screenshot indicators.
     * Case-insensitive check for "screenshot" which covers:
     * - Screenshot_20240115_123456.png (filename)
     * - /Pictures/Screenshots/ (directory)
     * - DCIM/Screenshots/ (directory)
     */
    private fun containsScreenshotIndicator(path: String): Boolean {
        return path.lowercase().contains("screenshot")
    }
}