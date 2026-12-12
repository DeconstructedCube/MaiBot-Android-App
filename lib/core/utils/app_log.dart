import 'dart:developer' as developer;

import 'package:flutter/foundation.dart';

class Log {
  const Log._();

  static const int _maxBufferLines = 500;
  static final List<String> _recentLogs = <String>[];

  static void d(Object? message, {String tag = 'MaiBot'}) {
    if (kDebugMode) {
      _emit('D', tag, message, 500);
    }
  }

  static void i(Object? message, {String tag = 'MaiBot'}) {
    _emit('I', tag, message, 800);
  }

  static void w(Object? message, {String tag = 'MaiBot'}) {
    _emit('W', tag, message, 900);
  }

  static void e(Object? message, {String tag = 'MaiBot'}) {
    _emit('E', tag, message, 1000);
  }

  /// 导出最近的应用层日志（供诊断日志包收集，包含 Release 模式下的信息/警告/错误）
  static String dumpRecentLogs() {
    if (_recentLogs.isEmpty) return '';
    return _recentLogs.join('\n');
  }

  static void _emit(String level, String tag, Object? message, int devLevel) {
    final text = message?.toString() ?? 'null';
    final now = DateTime.now().toIso8601String();
    final line = '$now [$level][$tag] $text';
    _recentLogs.add(line);
    if (_recentLogs.length > _maxBufferLines) {
      _recentLogs.removeAt(0);
    }
    developer.log(text, name: tag, level: devLevel);
    if (!kReleaseMode) {
      debugPrint('[$level][$tag] $text');
    }
  }
}
