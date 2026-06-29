import 'dart:async';
import 'dart:convert';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'rtc_interface.dart'; // IRTCService

// ─── RTC event types ─────────────────────────────

enum FunintRtcEvent {
  initialized,
  connected,
  joinedChannel,
  localStream,
  remoteUserJoined,
  remoteUserLeft,
  connectionState,
  messageReceived,
  messageSent,
  screenShareStarted,
  screenShareStopped,
  userMuteAudio,
  leftChannel,
  error,
  unknown,
}

class FunintRtcEventData {
  final FunintRtcEvent event;
  final Map<String, dynamic> raw;
  FunintRtcEventData(this.event, this.raw);
  String? get channel => raw['channel'] as String?;
  String? get uid => raw['uid'] as String?;
  String? get message => raw['message'] as String?;
  String? get sender => raw['sender'] as String?;
  String? get state => raw['state'] as String?;
  bool? get muted => raw['muted'] as bool?;
}

class _Permissions {
  static const voice = ['join', 'publish_audio', 'chat', 'signal'];
  static const video = [
    'join',
    'publish_audio',
    'publish_video',
    'chat',
    'signal',
  ];
  static const videoWithScreenShare = [...video, 'screen_share'];
}

// ─── Main service ─────────────────────────────────

class FunintRtcService implements IRTCService {
  static const _methodChannel = MethodChannel('funint_rtc/methods');
  static const _eventChannel = EventChannel('funint_rtc/events');

  static const _apiBase = 'https://funint.online';
  static const _apiSecret = '';
  static const _appId = 'hapi';

  bool _initialized = false;
  bool _isDisposed = false;
  bool _isMuted = false;
  bool _isVideoEnabled = true;
  String? _currentRoomId, _currentUserId, _currentMode;
  Timer? _tokenRefreshTimer;

  final _eventController = StreamController<FunintRtcEventData>.broadcast();

  // ─── Public getters ─────────────────────────────

  @override
  bool isMuted() => _isMuted;
  bool get isVideoEnabled => _isVideoEnabled;
  bool get isInRoom => _currentRoomId != null;
  String? get currentRoomId => _currentRoomId;

  @override
  Stream<Map<String, dynamic>> get events =>
      _eventController.stream.map((e) => e.raw);

  // ─── IRTCService implementation ──────────────────

  @override
  Future<void> initialize() async {
    if (_initialized || _isDisposed) return;
    _initialized = true;
    _eventChannel.receiveBroadcastStream().listen(
      (raw) {
        if (_isDisposed || raw is! Map) return;
        final data = Map<String, dynamic>.from(raw);
        _eventController.add(
          FunintRtcEventData(_parseEvent(data['event'] ?? ''), data),
        );
      },
      onError: (e) {
        if (!_isDisposed) _emitError('EventChannel error: $e');
      },
    );
    if (!_isDisposed) {
      _eventController.add(
        FunintRtcEventData(FunintRtcEvent.initialized, {
          'event': 'initialized',
        }),
      );
    }
  }

  @override
  Future<void> joinChannel(String channelName, String token, String uid) =>
      joinVoiceRoom(channelName, uid); // token ignored, we fetch our own

  @override
  Future<void> leaveChannel() => leaveRoom();

  @override
  Future<void> enableLocalAudio(bool enable) => muteLocalAudio(!enable);

  @override
  void dispose() {
    if (_isDisposed) return;
    _isDisposed = true;
    _tokenRefreshTimer?.cancel();
    leaveRoom();
    _eventController.close();
    _initialized = false;
  }

  // ─── Public API ──────────────────────────────────

  Future<void> joinVoiceRoom(String roomId, String userId) =>
      _join(roomId, userId, 'voice');

  Future<void> joinVideoRoom(
    String roomId,
    String userId, {
    bool withScreenShare = false,
  }) => _join(roomId, userId, 'video', withScreenShare: withScreenShare);

  Future<void> leaveRoom() async {
    if (_isDisposed) return;
    _tokenRefreshTimer?.cancel();
    _currentRoomId = _currentUserId = _currentMode = null;
    _isMuted = false;
    _isVideoEnabled = true;
    await _methodChannel.invokeMethod('leave');
  }

  Future<void> muteLocalAudio(bool mute) async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('muteAudio', {'mute': mute});
    _isMuted = mute;
    if (!_isDisposed) {
      _eventController.add(
        FunintRtcEventData(FunintRtcEvent.userMuteAudio, {
          'event': 'userMuteAudio',
          'uid': 'local',
          'muted': mute,
        }),
      );
    }
  }

  Future<void> toggleMute() => muteLocalAudio(!_isMuted);

  Future<void> setSpeakerphone(bool on) async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('setSpeakerphone', {'on': on});
  }

  Future<void> setNoiseCancellation(bool enabled) async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('setNoiseCancellation', {
      'enabled': enabled,
    });
  }

  Future<void> setVideoEnabled(bool enabled) async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('setVideoEnabled', {'enabled': enabled});
    _isVideoEnabled = enabled;
  }

  Future<void> toggleVideo() => setVideoEnabled(!_isVideoEnabled);

  Future<void> attachRenderers() async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('attachRenderers');
  }

  Future<void> startScreenShare() async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('startScreenShare');
  }

  Future<void> stopScreenShare() async {
    if (_isDisposed) return;
    await _methodChannel.invokeMethod('stopScreenShare');
  }

  Future<void> sendMessage(String text) async {
    if (_isDisposed || !isInRoom) return;
    await _methodChannel.invokeMethod('sendMessage', {'message': text});
    if (!_isDisposed) {
      _eventController.add(
        FunintRtcEventData(FunintRtcEvent.messageSent, {
          'event': 'messageSent',
          'message': text,
          'sender': _currentUserId ?? 'me',
        }),
      );
    }
  }

  Future<void> sendEmoji(String emoji) => sendMessage(emoji);

  // ─── Internal helpers ────────────────────────────

  FunintRtcEvent _parseEvent(String name) => switch (name) {
    'initialized' => FunintRtcEvent.initialized,
    'connected' => FunintRtcEvent.connected,
    'joinedChannel' => FunintRtcEvent.joinedChannel,
    'localStream' => FunintRtcEvent.localStream,
    'remoteUserJoined' => FunintRtcEvent.remoteUserJoined,
    'remoteUserLeft' => FunintRtcEvent.remoteUserLeft,
    'connectionState' => FunintRtcEvent.connectionState,
    'messageReceived' => FunintRtcEvent.messageReceived,
    'messageSent' => FunintRtcEvent.messageSent,
    'screenShareStarted' => FunintRtcEvent.screenShareStarted,
    'screenShareStopped' => FunintRtcEvent.screenShareStopped,
    'userMuteAudio' => FunintRtcEvent.userMuteAudio,
    'leftChannel' => FunintRtcEvent.leftChannel,
    'error' => FunintRtcEvent.error,
    _ => FunintRtcEvent.unknown,
  };

  Future<String> _fetchToken(
    String roomId,
    String userId,
    String rtcMode, {
    bool withScreenShare = false,
  }) async {
    if (_isDisposed) throw Exception('Service is disposed');

    final permissions = switch (rtcMode) {
      'video' =>
        withScreenShare
            ? _Permissions.videoWithScreenShare
            : _Permissions.video,
      _ => _Permissions.voice,
    };

    final response = await http
        .post(
          Uri.parse('$_apiBase/client/rtc/token'),
          headers: {
            'Content-Type': 'application/json',
            'Authorization': 'Bearer $_apiSecret',
          },
          body: jsonEncode({
            'app_name': _appId,
            'external_user_id': userId,
            'room_id': roomId,
            'role': 'publisher',
            'rtc_mode': rtcMode,
            'permissions': permissions,
          }),
        )
        .timeout(const Duration(seconds: 10));

    if (response.statusCode != 200 && response.statusCode != 201) {
      throw Exception(
        'Token fetch failed [${response.statusCode}]: ${response.body}',
      );
    }
    final data = jsonDecode(response.body) as Map<String, dynamic>;
    final token = data['access_token'] ?? data['accessToken'] ?? data['token'];
    if (token == null) throw Exception('No token in response: $data');

    _scheduleTokenRefresh(roomId, userId, rtcMode);
    return token as String;
  }

  void _scheduleTokenRefresh(String roomId, String userId, String rtcMode) {
    _tokenRefreshTimer?.cancel();
    _tokenRefreshTimer = Timer(const Duration(minutes: 55), () async {
      if (!isInRoom || _isDisposed) return;
      try {
        final newToken = await _fetchToken(roomId, userId, rtcMode);
        await _methodChannel.invokeMethod('refreshToken', {
          'token': newToken,
          'roomId': roomId,
          'rtcMode': rtcMode,
        });
      } catch (e) {
        _emitError('Token refresh failed: $e');
      }
    });
  }

  Future<void> _join(
    String roomId,
    String userId,
    String rtcMode, {
    bool withScreenShare = false,
  }) async {
    if (_isDisposed) throw Exception('Service is disposed');
    if (!_initialized) await initialize();
    _currentRoomId = roomId;
    _currentUserId = userId;
    _currentMode = rtcMode;
    try {
      final token = await _fetchToken(
        roomId,
        userId,
        rtcMode,
        withScreenShare: withScreenShare,
      );
      await _methodChannel.invokeMethod('join', {
        'token': token,
        'roomId': roomId,
        'rtcMode': rtcMode,
      });
    } catch (e) {
      _currentRoomId = _currentUserId = _currentMode = null;
      _emitError('Join failed: $e');
      rethrow;
    }
  }

  void _emitError(String message) {
    if (_isDisposed) return;
    _eventController.add(
      FunintRtcEventData(FunintRtcEvent.error, {
        'event': 'error',
        'message': message,
      }),
    );
  }
}
