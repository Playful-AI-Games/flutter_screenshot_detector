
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

    override fun onAttachedToEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        contentResolver = binding.applicationContext.contentResolver
        channel = EventChannel(binding.binaryMessenger, "com.ss.detect/events")
        channel.setStreamHandler(this)
    }

    override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setStreamHandler(null)
        contentResolver = null
        screenshotObserver = null
        unregisterScreenCaptureCallback()
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        registerScreenCaptureCallback()
    }

    override fun onDetachedFromActivity() {
        unregisterScreenCaptureCallback()
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
        registerScreenCaptureCallback()
    }

    override fun onDetachedFromActivityForConfigChanges() {
        unregisterScreenCaptureCallback()
        activity = null
    }

    private fun registerScreenCaptureCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.d("INFO","Android 14 detected")
            screenCaptureCallback = Activity.ScreenCaptureCallback {
                eventSink?.success(mapOf(
                    "method" to "screen_capture_callback",
                    "timestamp" to System.currentTimeMillis()
                ))
            }
            Log.d("INFO","SS CAPTURED")
            activity?.registerScreenCaptureCallback(
                activity!!.mainExecutor,
                screenCaptureCallback!!
            )
        }
    }

    private fun unregisterScreenCaptureCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && screenCaptureCallback != null) {
            activity?.unregisterScreenCaptureCallback(screenCaptureCallback!!)
            screenCaptureCallback = null
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events

        // Set up content observer for older Android versions
        screenshotObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                uri?.let {
                    Log.d("ScreenshotDetect", "ContentObserver onChange: $it")
                    if (isScreenshotUri(it)) {
                        eventSink?.success(mapOf(
                            "method" to "content_observer",
                            "timestamp" to System.currentTimeMillis(),
                            "path" to it.toString()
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
        // Register screen capture callback for Android 14+
        registerScreenCaptureCallback()
    }

    override fun onCancel(arguments: Any?) {
        contentResolver?.unregisterContentObserver(screenshotObserver!!)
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
     */
    private fun isScreenshotUri(uri: Uri): Boolean {
        val resolver = contentResolver ?: return false

        // Columns to query - try both DATA (file path) and DISPLAY_NAME (filename)
        val projection = arrayOf(
            MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH
        )

        var cursor: Cursor? = null
        try {
            cursor = resolver.query(uri, projection, null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                // Check file path (DATA column) - deprecated but still works
                val dataIndex = cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                if (dataIndex >= 0) {
                    val filePath = cursor.getString(dataIndex)
                    if (filePath != null && containsScreenshotIndicator(filePath)) {
                        Log.d("ScreenshotDetect", "Screenshot detected via DATA path: $filePath")
                        return true
                    }
                }

                // Check display name (filename)
                val displayNameIndex = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                if (displayNameIndex >= 0) {
                    val displayName = cursor.getString(displayNameIndex)
                    if (displayName != null && containsScreenshotIndicator(displayName)) {
                        Log.d("ScreenshotDetect", "Screenshot detected via display name: $displayName")
                        return true
                    }
                }

                // Check relative path (Android 10+)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val relativePathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                    if (relativePathIndex >= 0) {
                        val relativePath = cursor.getString(relativePathIndex)
                        if (relativePath != null && containsScreenshotIndicator(relativePath)) {
                            Log.d("ScreenshotDetect", "Screenshot detected via relative path: $relativePath")
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("ScreenshotDetect", "Error querying MediaStore for screenshot path", e)
        } finally {
            cursor?.close()
        }

        return false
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