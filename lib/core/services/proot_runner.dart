import 'dart:async';
import 'dart:convert';
import 'dart:io';

import '../utils/app_log.dart';
import '../utils/runtime_envir.dart';
import '../config/app_config.dart';
import '../constants/scripts.dart' as scripts;
import '../utils/file_utils.dart';

/// PRoot 执行结果封装
class ProotExecResult {
  final bool success;
  final int exitCode;
  final String stdout;
  final String stderr;
  final String output;

  const ProotExecResult({
    required this.success,
    required this.exitCode,
    required this.stdout,
    required this.stderr,
    required this.output,
  });
}

/// 统一容器运行时（fake-chroot-ng）环境参数构建与进程执行服务（单一事实源 SSOT）
class ProotRunner {
  /// 容器运行时可执行文件路径
  static String get binaryPath => '${RuntimeEnvir.binPath}/chroot-ng';

  /// 虚拟 /proc 补充映射表（chroot-ng 已内置合成 loadavg/stat/uptime/version，这里仅保留其余条目）
  static const List<List<String>> fakeProcEntries = [
    ['.vmstat', '/proc/vmstat'],
    ['.meminfo', '/proc/meminfo'],
    ['.cpuinfo', '/proc/cpuinfo'],
    ['.sysctl_entry_cap_last_cap', '/proc/sys/kernel/cap_last_cap'],
    ['.sysctl_inotify_max_user_watches', '/proc/sys/fs/inotify/max_user_watches'],
  ];

  /// 收集并构建虚拟 /proc 文件挂载列表，避免 Android 内核权限限制导致 Python/uv 崩溃
  static List<String> getFakeProcBindings() {
    final binds = <String>[];
    for (final pair in fakeProcEntries) {
      final fakeFile = File('${scripts.ubuntuPath}/proc/${pair.first}');
      if (fakeFile.existsSync()) {
        binds.addAll(['-b', '${fakeFile.path}:${pair.last}']);
      }
    }
    return binds;
  }

  /// 获取宿主机代理环境变量导出脚本片段（支持 VPN / 代理穿透）
  static String getProxyExportScript() {
    const envKeys = [
      'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy',
      'HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY',
    ];
    final proxyExports = StringBuffer();
    for (final key in envKeys) {
      final val = Platform.environment[key];
      if (val != null && val.isNotEmpty) {
        proxyExports.write('export $key="$val"; ');
      }
    }
    return proxyExports.toString();
  }

  /// 获取统一的容器内环境变量映射（通过 chroot-ng -E 注入 guest）
  static Map<String, String> getProotEnv({Map<String, String>? extraEnv}) {
    final env = <String, String>{
      'HOME': '/root',
      'PATH': '/root/.local/bin:/root/MaiBot/.venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
      'TERM': 'xterm-256color',
      'COLORTERM': 'truecolor',
      'FORCE_COLOR': '1',
      'CLICOLOR_FORCE': '1',
      'CLICOLOR': '1',
      'PYTHONUNBUFFERED': '1',
      'PYTHONIOENCODING': 'utf-8',
      'PYTHON_COLORS': '1',
      'RICH_FORCE_COLOR': '1',
      'LOGURU_COLORIZE': 'true',
      'UV_COLOR': 'always',
      'UV_PROGRESS_MODE': 'visual',
      'UV_NO_PROGRESS': '0',
      'UV_INDEX_URL': MirrorRegistry.activePypiMirror,
      'PIP_NO_COLOR': '0',
      'LANG': 'C.UTF-8',
      'LC_ALL': 'C.UTF-8',
      'DEBIAN_FRONTEND': 'noninteractive',
      'GIT_TERMINAL_PROMPT': '0',
      'UV_LINK_MODE': 'copy',
      'MAIBOT_LEGACY_0X_UPGRADE_CONFIRMED': '1',
      'TMPDIR': '/tmp',
      'TEMP': '/tmp',
      'TMP': '/tmp',
      if (MirrorRegistry.isDirectNetwork) 'MAIBOT_DIRECT_NETWORK': '1',
    };
    if (extraEnv != null) {
      env.addAll(extraEnv);
    }
    return env;
  }

  /// 获取传给 chroot-ng 宿主进程自身的环境变量（用于宿主 TMPDIR 与进程角色追踪）
  static Map<String, String> getHostEnv({Map<String, String>? extraEnv}) {
    final env = <String, String>{
      'TMPDIR': RuntimeEnvir.tmpPath,
      'TERM': 'xterm-256color',
      'COLORTERM': 'truecolor',
    };
    if (extraEnv != null) {
      env.addAll(extraEnv);
    }
    return env;
  }

  static String _resolveEffectiveWorkDir(String workingDir) {
    final trimmed = workingDir.trim();
    if (trimmed.isEmpty || trimmed == '/') {
      return '/';
    }
    final normalized = trimmed.startsWith('/') ? trimmed : '/$trimmed';
    if (Directory('${scripts.ubuntuPath}$normalized').existsSync()) {
      return normalized;
    }
    if (Directory('${scripts.ubuntuPath}/root').existsSync()) {
      return '/root';
    }
    return '/';
  }

  /// 构建完整的 chroot-ng CLI 启动参数列表
  static List<String> buildProotArgs({
    String scriptCommand = '',
    String workingDir = '/root',
    bool isInteractive = false,
    bool enableRewrite = false,
    Map<String, String>? extraEnv,
  }) {
    Directory(RuntimeEnvir.tmpPath).createSync(recursive: true);
    final procBinds = getFakeProcBindings();
    final proxyScript = getProxyExportScript();
    final effectiveWorkDir = _resolveEffectiveWorkDir(workingDir);
    final guestEnv = getProotEnv(extraEnv: extraEnv);
    final envArgs = <String>[];
    guestEnv.forEach((key, value) {
      if (key.isNotEmpty && !key.contains('=')) {
        envArgs.addAll(['-E', '$key=$value']);
      }
    });

    final innerShellCommand = StringBuffer();
    innerShellCommand.write('export PATH=/root/.local/bin:/root/MaiBot/.venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; ');
    innerShellCommand.write(proxyScript);
    innerShellCommand.write('mkdir -p /tmp /var/tmp; ');
    innerShellCommand.write('cd $workingDir 2>/dev/null || cd /root 2>/dev/null || cd /; ');

    if (isInteractive) {
      innerShellCommand.write(
        'export HOME=/root; '
        'export PATH="/root/.local/bin:/root/MaiBot/.venv/bin:\$PATH"; '
        'export PS1="\\[\\033[01;32m\\]\\u@maibot\\[\\033[00m\\]:\\[\\033[01;34m\\]\\w\\[\\033[00m\\]# "; '
        'shopt -s checkwinsize 2>/dev/null; '
        'if [ -f /root/MaiBot/.venv/bin/activate ]; then . /root/MaiBot/.venv/bin/activate; fi; '
        'if command -v script >/dev/null 2>&1; then '
        '    exec script -q -e -c "/bin/bash -i" /dev/null; '
        'elif [ -x /bin/bash ]; then '
        '    exec /bin/bash -i; '
        'else '
        '    exec /bin/sh -i; '
        'fi'
      );
    } else {
      innerShellCommand.write(scriptCommand);
    }

    return [
      '-u',
      '-l',
      if (enableRewrite || isInteractive) '-R',
      '--shared-proc',
      if (Directory('/sys').existsSync()) ...['-b', '/sys:/sys'],
      '-b', '${RuntimeEnvir.tmpPath}:/tmp',
      '-b', '${RuntimeEnvir.tmpPath}:/dev/shm',
      ...procBinds,
      '-w', effectiveWorkDir,
      ...envArgs,
      scripts.ubuntuPath,
      '/bin/sh', '-c',
      innerShellCommand.toString(),
    ];
  }

  /// 在容器中执行单次命令并获取完整执行结果与流式日志
  static Future<ProotExecResult> runCommand(
    String command, {
    Function(String)? onLog,
    Duration timeout = const Duration(minutes: 10),
    String workingDir = '/root',
    Map<String, String>? extraEnv,
    bool enableRewrite = false,
  }) async {
    final prootPath = binaryPath;
    final args = buildProotArgs(
      scriptCommand: command,
      workingDir: workingDir,
      isInteractive: false,
      enableRewrite: enableRewrite,
      extraEnv: extraEnv,
    );
    final env = getHostEnv(extraEnv: extraEnv);

    final stdoutBuffer = StringBuffer();
    final stderrBuffer = StringBuffer();
    final allOutputBuffer = StringBuffer();

    try {
      if (onLog != null) {
        final process = await Process.start(prootPath, args, environment: env);
        final stdoutDone = Completer<void>();
        final stderrDone = Completer<void>();

        final stdoutSub = process.stdout
            .transform(const Utf8Decoder(allowMalformed: true))
            .listen(
              (data) {
                stdoutBuffer.write(data);
                allOutputBuffer.write(data);
                onLog(data.toTerminalCrlf());
              },
              onError: (e) {
                Log.w('PRoot stdout read error: $e', tag: 'ProotRunner');
                if (!stdoutDone.isCompleted) stdoutDone.complete();
              },
              onDone: () {
                if (!stdoutDone.isCompleted) stdoutDone.complete();
              },
            );

        final stderrSub = process.stderr
            .transform(const Utf8Decoder(allowMalformed: true))
            .listen(
              (data) {
                stderrBuffer.write(data);
                allOutputBuffer.write(data);
                onLog(data.toTerminalCrlf());
              },
              onError: (e) {
                Log.w('PRoot stderr read error: $e', tag: 'ProotRunner');
                if (!stderrDone.isCompleted) stderrDone.complete();
              },
              onDone: () {
                if (!stderrDone.isCompleted) stderrDone.complete();
              },
            );

        bool timedOut = false;
        final exitCode = await process.exitCode.timeout(timeout, onTimeout: () {
          timedOut = true;
          process.kill(ProcessSignal.sigkill);
          return -1;
        });

        if (timedOut) {
          await stdoutSub.cancel();
          await stderrSub.cancel();
        } else {
          await Future.wait([stdoutDone.future, stderrDone.future])
              .timeout(const Duration(milliseconds: 500), onTimeout: () {
            unawaited(stdoutSub.cancel());
            unawaited(stderrSub.cancel());
            return const [];
          });
        }

        return ProotExecResult(
          success: exitCode == 0,
          exitCode: exitCode,
          stdout: stdoutBuffer.toString().trim(),
          stderr: stderrBuffer.toString().trim(),
          output: allOutputBuffer.toString().trim(),
        );
      } else {
        final res = await Process.run(prootPath, args, environment: env).timeout(timeout, onTimeout: () {
          return ProcessResult(-1, -1, '', 'Timed out');
        });

        return ProotExecResult(
          success: res.exitCode == 0,
          exitCode: res.exitCode,
          stdout: res.stdout.toString().trim(),
          stderr: res.stderr.toString().trim(),
          output: '${res.stdout}\n${res.stderr}'.trim(),
        );
      }
    } catch (e) {
      return ProotExecResult(
        success: false,
        exitCode: -1,
        stdout: '',
        stderr: e.toString(),
        output: '执行失败: $e',
      );
    }
  }
}
