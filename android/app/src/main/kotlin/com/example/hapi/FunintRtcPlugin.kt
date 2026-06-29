package com.example.hapi

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.rtcone.sdk.RtcServiceSdk
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import org.webrtc.EglBase
import org.webrtc.SurfaceViewRenderer

class FunintRtcPlugin :
    FlutterPlugin,
    MethodChannel.MethodCallHandler,
    ActivityAware,
    PluginRegistry.ActivityResultListener {

    private lateinit var methodChannel: MethodChannel
    private lateinit var eventChannel: EventChannel
    private lateinit var context: Context
    private var activity: Activity? = null
    private var rtc: RtcServiceSdk? = null
    private var eventSink: EventChannel.EventSink? = null
    private var isVideoMode = false
    private var currentRoomId: String? = null

    private val activeRemoteUsers = mutableSetOf<String>()
    private val SCREEN_SHARE_REQUEST_CODE = 1001
    private val TAG = "FunintRTC"
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        var localRenderer: SurfaceViewRenderer? = null
        var remoteRenderer: SurfaceViewRenderer? = null
        val rootEglBase: EglBase by lazy { EglBase.create() }
    }

    // ── Engine lifecycle ──────────────────────────────────────────────────────

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methodChannel = MethodChannel(binding.binaryMessenger, "funint_rtc/methods")
        methodChannel.setMethodCallHandler(this)
        eventChannel = EventChannel(binding.binaryMessenger, "funint_rtc/events")
        eventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, sink: EventChannel.EventSink?) { eventSink = sink }
            override fun onCancel(arguments: Any?) { eventSink = null }
        })
        binding.platformViewRegistry.registerViewFactory(
            "funint_rtc_video_view",
            RtcVideoViewFactory(binding.applicationContext)
        )
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methodChannel.setMethodCallHandler(null)
        releaseRtc()
    }

    // ── Activity lifecycle ────────────────────────────────────────────────────

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        binding.addActivityResultListener(this)
    }
    override fun onDetachedFromActivityForConfigChanges() { activity = null }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
        binding.addActivityResultListener(this)
    }
    override fun onDetachedFromActivity() { activity = null }

    // ── Screen share result ───────────────────────────────────────────────────

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != SCREEN_SHARE_REQUEST_CODE) return false
        if (resultCode == Activity.RESULT_OK && data != null) {
            rtc?.startScreenShare(data, object : MediaProjection.Callback() {
                override fun onStop() { emit("screenShareStopped") }
            })
            emit("screenShareStarted")
        } else {
            emitError("Screen share permission denied")
        }
        return true
    }

    // ── Method channel ────────────────────────────────────────────────────────

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "join" -> handleJoin(call, result)
            "refreshToken" -> handleRefreshToken(call, result)
            "attachRenderers" -> {
                doAttachRenderers()
                result.success(null)
            }
            "leave" -> { releaseRtc(); result.success(null) }
            "muteAudio" -> { 
                rtc?.muteLocalAudio(call.argument<Boolean>("mute") ?: true)
                emit("userMuteAudio", mapOf("uid" to "local", "muted" to (call.argument<Boolean>("mute") ?: true)))
                result.success(null)
            }
            "setVideoEnabled" -> { 
                rtc?.setLocalVideoEnabled(call.argument<Boolean>("enabled") ?: false)
                result.success(null)
            }
            "setNoiseCancellation" -> { 
                rtc?.setNoiseCancellationEnabled(call.argument<Boolean>("enabled") ?: true)
                result.success(null)
            }
            "setSpeakerphone" -> { 
                rtc?.setSpeakerphoneOn(call.argument<Boolean>("on") ?: true)
                result.success(null)
            }
            "sendMessage" -> {
                val msg = call.argument<String>("message")
                if (msg.isNullOrEmpty()) { 
                    result.error("NO_MESSAGE", "message required", null)
                    return
                }
                rtc?.sendMessage(msg)
                emit("messageSent", mapOf("message" to msg, "sender" to "local"))
                result.success(null)
            }
            "startScreenShare" -> {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                activity?.startActivityForResult(mgr.createScreenCaptureIntent(), SCREEN_SHARE_REQUEST_CODE)
                    ?: result.error("NO_ACTIVITY", "Activity not attached", null)
                result.success(null)
            }
            "stopScreenShare" -> { 
                rtc?.stopScreenShare()
                emit("screenShareStopped")
                result.success(null)
            }
            "getConnectionState" -> {
                // Return current connection state
                result.success(mapOf(
                    "isConnected" to (rtc != null),
                    "isVideoMode" to isVideoMode,
                    "roomId" to currentRoomId
                ))
            }
            else -> result.notImplemented()
        }
    }

    // ── Join ──────────────────────────────────────────────────────────────────

    private fun handleJoin(call: MethodCall, result: MethodChannel.Result) {
        val token = call.argument<String>("token") ?: return result.error("NO_TOKEN", "token required", null)
        val roomId = call.argument<String>("roomId") ?: return result.error("NO_ROOM", "roomId required", null)
        val rtcMode = call.argument<String>("rtcMode") ?: "voice"

        // Release previous RTC instance
        releaseRtc()
        activeRemoteUsers.clear()
        isVideoMode = rtcMode == "video"
        currentRoomId = roomId

        // Create config based on mode
        val config = if (isVideoMode) {
            RtcServiceSdk.Config.videoCall("https://funint.online", token, roomId)
        } else {
            RtcServiceSdk.Config.audioRoom("https://funint.online", token, roomId)
        }

        rtc = RtcServiceSdk(context, config, buildListener(roomId))

        // Connect based on mode
        if (isVideoMode) {
            // For video: attach renderers and connect with video
            doAttachRenderers()
            rtc?.connectAndJoinVideoCall(roomId, RtcServiceSdk.VideoEffects.natural().toJson())
        } else {
            // For voice: just connect without video
            rtc?.connectAndJoin()
        }

        result.success(null)
    }

    private fun handleRefreshToken(call: MethodCall, result: MethodChannel.Result) {
        val token = call.argument<String>("token") ?: return result.error("NO_TOKEN", "token required", null)
        val roomId = call.argument<String>("roomId") ?: return result.error("NO_ROOM", "roomId required", null)
        val rtcMode = call.argument<String>("rtcMode") ?: "voice"

        releaseRtc()
        isVideoMode = rtcMode == "video"
        currentRoomId = roomId

        val config = if (isVideoMode) {
            RtcServiceSdk.Config.videoCall("https://funint.online", token, roomId)
        } else {
            RtcServiceSdk.Config.audioRoom("https://funint.online", token, roomId)
        }

        rtc = RtcServiceSdk(context, config, buildListener(roomId))

        if (isVideoMode) {
            doAttachRenderers()
            rtc?.connectAndJoinVideoCall(roomId, RtcServiceSdk.VideoEffects.natural().toJson())
        } else {
            rtc?.connectAndJoin()
        }

        result.success(null)
    }

    // ── Renderer attachment ───────────────────────────────────────────────────

    private fun doAttachRenderers() {
        if (!isVideoMode) {
            Log.d(TAG, "Skipping renderer attachment - voice mode")
            return
        }
        
        val local = localRenderer
        val remote = remoteRenderer
        val sdk = rtc
        
        if (local != null && remote != null && sdk != null) {
            sdk.attachRenderers(local, remote)
            Log.d(TAG, "✅ attachRenderers done")
        } else {
            Log.w(TAG, "⚠ attachRenderers skipped - local=${local != null} remote=${remote != null} sdk=${sdk != null}")
        }
    }

    // ── SDK listener ─────────────────────────────────────────────────────────

    private fun buildListener(roomId: String): RtcServiceSdk.Listener {
        return object : RtcServiceSdk.Listener {

            override fun onConnected(socketId: String) {
                Log.d(TAG, "Socket connected: $socketId")
                emit("connected", mapOf("socketId" to socketId))
            }

            override fun onRoomJoined(roomId: String) {
                Log.d(TAG, "Room joined: $roomId")
                emit("joinedChannel", mapOf("channel" to roomId))
                
                // Only attach renderers for video mode
                if (isVideoMode) {
                    mainHandler.post { doAttachRenderers() }
                }
            }

            override fun onLocalStream(stream: org.webrtc.MediaStream) {
                Log.d(TAG, "Local stream: ${stream.id}")
                emit("localStream", mapOf("streamId" to stream.id))
                
                // Only attach renderers for video mode
                if (isVideoMode) {
                    mainHandler.post { doAttachRenderers() }
                }
            }

            override fun onRemoteStream(stream: org.webrtc.MediaStream) {
                val uid = stream.id
                Log.d(TAG, "Remote stream: $uid")
                
                if (activeRemoteUsers.add(uid)) {
                    emit("remoteUserJoined", mapOf("uid" to uid))
                }
                
                // Only attach renderers for video mode
                if (isVideoMode) {
                    mainHandler.post { doAttachRenderers() }
                }
            }

            override fun onRtcConnectionIndicatorChanged(indicator: RtcServiceSdk.ConnectionIndicator) {
                Log.d(TAG, "State: ${indicator.name}")
                emit("connectionState", mapOf("state" to indicator.name))
                
                when (indicator) {
                    RtcServiceSdk.ConnectionIndicator.IN_ROOM -> {
                        // Successfully connected
                        emit("connected", mapOf("roomId" to roomId))
                    }
                    RtcServiceSdk.ConnectionIndicator.FAILED -> {
                        emitError("Connection failed")
                    }
                    RtcServiceSdk.ConnectionIndicator.DISCONNECTED -> {
                        // Clean up remote users
                        activeRemoteUsers.toList().forEach { 
                            emit("remoteUserLeft", mapOf("uid" to it))
                        }
                        activeRemoteUsers.clear()
                    }
                    else -> { /* Other states */ }
                }
            }

            override fun onError(message: String) {
                Log.e(TAG, "RTC error: $message")
                emitError(message)
            }
        }
    }

    // ── Release ───────────────────────────────────────────────────────────────

    private fun releaseRtc() {
        rtc?.leaveRoom()
        rtc?.release()
        rtc = null
        activeRemoteUsers.clear()
        currentRoomId = null
        isVideoMode = false
        emit("leftChannel", mapOf("channel" to currentRoomId))
        Log.d(TAG, "RTC released")
    }

    // ── Emit helpers ──────────────────────────────────────────────────────────

    private fun emit(event: String, extra: Map<String, Any?> = emptyMap()) {
        val payload = mutableMapOf<String, Any?>("event" to event).apply { putAll(extra) }
        mainHandler.post { 
            try {
                eventSink?.success(payload)
            } catch (e: Exception) {
                Log.e(TAG, "Error emitting event: $e")
            }
        }
    }

    private fun emitError(message: String) = emit("error", mapOf("message" to message))
}

// ── Video view factory ──────────────────────────────────────────────────────

class RtcVideoViewFactory(private val context: Context) :
    PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, id: Int, args: Any?): PlatformView {
        val isLocal = (args as? Map<*, *>)?.get("isLocal") as? Boolean ?: true
        return RtcVideoView(context, isLocal)
    }
}

class RtcVideoView(context: Context, private val isLocal: Boolean) : PlatformView {
    private val renderer = SurfaceViewRenderer(context)

    init {
        renderer.init(FunintRtcPlugin.rootEglBase.eglBaseContext, null)
        renderer.setEnableHardwareScaler(true)
        renderer.setMirror(isLocal)
        
        // Important: Don't set Z-order on top for Flutter compatibility
        // renderer.setZOrderOnTop(false) - this is default

        if (isLocal) {
            FunintRtcPlugin.localRenderer = renderer
        } else {
            FunintRtcPlugin.remoteRenderer = renderer
        }
    }

    override fun getView(): View = renderer

    override fun dispose() {
        renderer.release()
        if (isLocal && FunintRtcPlugin.localRenderer == renderer) {
            FunintRtcPlugin.localRenderer = null
        }
        if (!isLocal && FunintRtcPlugin.remoteRenderer == renderer) {
            FunintRtcPlugin.remoteRenderer = null
        }
    }
}