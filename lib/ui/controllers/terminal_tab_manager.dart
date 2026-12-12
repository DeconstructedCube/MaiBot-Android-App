import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:get/get.dart';
import '../../core/utils/app_log.dart';
import 'package:xterm/xterm.dart';

import '../../../core/services/proot_runner.dart';
import '../../../core/utils/file_utils.dart';

/// 终端标签页类型
enum TerminalTabType {
  fixed, // 固定的MaiBot终端（只读）
  system, // 自定义交互终端（可写、可交互、可关闭）
}

/// 终端标签页数据模型
class TerminalTab {
  final String id;
  final String title;
  final TerminalTabType type;
  final Terminal terminal;
  bool isActive;
  final StreamSubscription? outputSubscription;
  final StreamSubscription? stderrSubscription;
  final Process? process;
  final void Function()? onDispose;

  TerminalTab({
    required this.id,
    required this.title,
    required this.type,
    required this.terminal,
    this.isActive = false,
    this.outputSubscription,
    this.stderrSubscription,
    this.process,
    this.onDispose,
  });

  void dispose() {
    onDispose?.call();
    outputSubscription?.cancel();
    stderrSubscription?.cancel();
    try {
      process?.stdin.close();
    } catch (_) {}
    try {
      process?.kill(ProcessSignal.sigkill);
    } catch (_) {}
  }
}

/// 多终端标签页管理器
class TerminalTabManager extends GetxController {
  // 所有终端标签页列表
  final RxList<TerminalTab> tabs = <TerminalTab>[].obs;
  int _tabCounter = 1;

  // 当前激活的标签页索引
  final RxInt activeTabIndex = 0.obs;

  // Termux 同款修饰键状态（有状态键）
  final RxBool isCtrlActive = false.obs;
  final RxBool isAltActive = false.obs;
  final RxBool isShiftActive = false.obs;

  /// 应用当前 CTRL / ALT / SHIFT 状态到输入序列并返回最终转义字符串（纯逻辑，便于测试）
  String transformKeyInput(String raw) {
    if (raw.isEmpty) return raw;
    String processed = raw;

    if (isShiftActive.value) {
      processed = processed.toUpperCase();
      isShiftActive.value = false;
    }

    if (isCtrlActive.value) {
      if (processed == '\x1b[A' ||
          processed == '\x1b[B' ||
          processed == '\x1b[C' ||
          processed == '\x1b[D') {
        processed = '\x1b[1;5${processed.substring(2)}';
      } else if (processed.length == 1) {
        final code = processed.toUpperCase().codeUnitAt(0);
        if (code >= 64 && code <= 95) {
          processed = String.fromCharCode(code - 64);
        } else if (code == 32) {
          processed = '\x00';
        }
      }
      isCtrlActive.value = false;
    }

    if (isAltActive.value) {
      if (processed == '\x1b[A' ||
          processed == '\x1b[B' ||
          processed == '\x1b[C' ||
          processed == '\x1b[D') {
        processed = '\x1b[1;3${processed.substring(2)}';
      } else {
        processed = '\x1b$processed';
      }
      isAltActive.value = false;
    }

    return processed;
  }

  /// 向当前活跃终端发送输入字符串（自动结合当前 CTRL / ALT / SHIFT 状态并自动复位）
  void dispatchKeyInput(String raw) {
    if (raw.isEmpty) return;
    final processed = transformKeyInput(raw);
    final tab = activeTab;
    if (tab != null && tab.process != null) {
      try {
        tab.process!.stdin.add(utf8.encode(processed));
      } catch (_) {}
    }
  }


  /// 初始化固定的终端标签页
  void initializeFixedTabs(Terminal maibotTerminal) {
    // 清空现有标签页
    tabs.clear();

    // 添加固定的MaiBot终端标签页
    final maibotTab = TerminalTab(
      id: 'fixed_maibot',
      title: 'MaiBot',
      type: TerminalTabType.fixed,
      terminal: maibotTerminal,
      isActive: true,
    );

    tabs.add(maibotTab);
    activeTabIndex.value = 0;
  }


  /// 切换到指定标签页
  void switchToTab(int index) {
    if (index >= 0 && index < tabs.length) {
      // 将所有标签页设为非激活状态
      for (var tab in tabs) {
        tab.isActive = false;
      }

      // 激活指定标签页
      tabs[index].isActive = true;
      activeTabIndex.value = index;

      Log.i('切换到标签页: ${tabs[index].title} (索引: $index)', tag: 'TerminalTabManager');
    }
  }

  /// 关闭指定标签页
  void closeTab(int index) {
    if (index < 0 || index >= tabs.length) {
      return;
    }

    final tab = tabs[index];

    // 固定标签页不能关闭
    if (tab.type == TerminalTabType.fixed) {
      Get.snackbar('提示', 'MaiBot终端不能关闭');
      return;
    }

    try {
      tab.dispose();
      tabs.removeAt(index);

      if (index == activeTabIndex.value) {
        final newIndex = (index > 0) ? index - 1 : 0;
        if (tabs.isNotEmpty) {
          switchToTab(newIndex);
        }
      } else if (index < activeTabIndex.value) {
        activeTabIndex.value = activeTabIndex.value - 1;
      }

      Log.i('关闭标签页: ${tab.title}', tag: 'TerminalTabManager');
    } catch (e) {
      Log.e('关闭标签页失败: $e', tag: 'TerminalTabManager');
    }
  }

  /// 创建新的系统交互终端
  Future<void> createNewSystemTab() async {
    final newId = 'system_${DateTime.now().millisecondsSinceEpoch}';
    _tabCounter++;
    final newTitle = '终端 $_tabCounter';
    final newTerminal = Terminal(maxLines: 5000);
    const roleEnv = {'MAIBOT_PROC_ROLE': 'interactive_terminal'};
    final runtimePath = ProotRunner.binaryPath;
    final args = ProotRunner.buildProotArgs(
      isInteractive: true,
      extraEnv: roleEnv,
    );
    final env = ProotRunner.getHostEnv(extraEnv: roleEnv);
    try {
      newTerminal.write('正在启动系统交互终端...\r\n\r\n');
      final process = await Process.start(runtimePath, args, environment: env);

      newTerminal.onOutput = (data) {
        if (isCtrlActive.value || isAltActive.value || isShiftActive.value) {
          dispatchKeyInput(data);
        } else {
          try {
            process.stdin.add(utf8.encode(data));
          } catch (_) {}
        }
      };

      int lastCols = 0;
      Timer? resizeDebounce;
      bool initialSized = false;
      bool tabDisposed = false;
      // 仅在列宽实质变化（如横竖屏切换）时同步 stty，避免软键盘升降导致行高变化污染交互编辑器/命令行
      newTerminal.onResize = (width, height, pixelWidth, pixelHeight) {
        if (tabDisposed || !initialSized || width == lastCols || width <= 0 || height <= 0) {
          return;
        }
        lastCols = width;
        resizeDebounce?.cancel();
        resizeDebounce = Timer(const Duration(milliseconds: 350), () {
          if (tabDisposed) return;
          try {
            process.stdin.add(utf8.encode('stty cols $width rows $height 2>/dev/null\n'));
          } catch (_) {}
        });
      };

      final initResizeTimer = Timer(const Duration(milliseconds: 220), () {
        if (tabDisposed) return;
        try {
          final cols = newTerminal.viewWidth > 0 ? newTerminal.viewWidth : 80;
          final rows = newTerminal.viewHeight > 0 ? newTerminal.viewHeight : 24;
          lastCols = cols;
          initialSized = true;
          process.stdin.add(utf8.encode('stty cols $cols rows $rows 2>/dev/null; clear\n'));
        } catch (_) {}
      });

      // ignore: cancel_subscriptions
      final subStdout = process.stdout
          .transform(const Utf8Decoder(allowMalformed: true))
          .listen((data) {
        newTerminal.write(data.toTerminalCrlf());
      });
      // ignore: cancel_subscriptions
      final subStderr = process.stderr
          .transform(const Utf8Decoder(allowMalformed: true))
          .listen((data) {
        newTerminal.write(data.toTerminalCrlf());
      });

      unawaited(process.exitCode.then((code) {
        resizeDebounce?.cancel();
        Log.d('System tab process exited with code $code', tag: 'TerminalTabManager');
        newTerminal.write('\r\n\x1b[33m[终端会话已退出: $code]\x1b[0m\r\n');
      }));

      final newTab = TerminalTab(
        id: newId,
        title: newTitle,
        type: TerminalTabType.system,
        terminal: newTerminal,
        isActive: false,
        outputSubscription: subStdout,
        stderrSubscription: subStderr,
        process: process,
        onDispose: () {
          tabDisposed = true;
          initResizeTimer.cancel();
          resizeDebounce?.cancel();
        },
      );

      tabs.add(newTab);
      switchToTab(tabs.length - 1);
    } catch (e) {
      Log.e('创建系统终端失败: $e', tag: 'TerminalTabManager');
      Get.snackbar('创建失败', '无法拉起交互终端: $e', snackPosition: SnackPosition.BOTTOM);
    }
  }

  /// 获取当前激活的标签页
  TerminalTab? get activeTab {
    if (activeTabIndex.value >= 0 && activeTabIndex.value < tabs.length) {
      return tabs[activeTabIndex.value];
    }
    return null;
  }

  @override
  void onClose() {
    // 清理资源

    // 关闭所有系统终端的进程与订阅
    for (var tab in tabs) {
      if (tab.type == TerminalTabType.system) {
        try {
          tab.dispose();
        } catch (e) {
          Log.e('清理终端资源失败: $e', tag: 'TerminalTabManager');
        }
      }
    }
    super.onClose();
  }
}
