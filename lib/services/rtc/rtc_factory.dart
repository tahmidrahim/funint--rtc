import 'package:hapi/services/rtc/rtc_interface.dart';

import 'funint_rtc_service.dart'; // renamed file

class RTCFactory {
  static IRTCService create() {
    return FunintRtcService(); // now implements IRTCService
  }
}
