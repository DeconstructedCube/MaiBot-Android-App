import 'dart:async';
import 'dart:io';

import 'package:material_ui/material_ui.dart';
import 'package:get/get.dart';
import 'package:permission_handler/permission_handler.dart';
import '../utils/app_dialog.dart';
import '../utils/app_log.dart';
import '../utils/runtime_envir.dart';
import '../constants/scripts.dart' as scripts;
import 'backend_process_manager.dart';
import '../utils/file_utils.dart';
import '../../ui/pages/settings/dialogs/backup_restore_dialog.dart';

/// 本地备份文件元数据条目
class BackupEntry {
  final File file;
  final DateTime modified;
  final int sizeBytes;

  const BackupEntry({
    required this.file,
    required this.modified,
    required this.sizeBytes,
  });
}

/// 备份与恢复服务：负责 MaiBot 全量备份与细粒度选择性模块恢复的底层文件与事务处理
class BackupService {
  /// 异步获取本地现有的所有有效备份条目（包含修改时间与大小，按修改时间倒序排列）
  static Future<List<BackupEntry>> getAvailableBackupEntriesAsync() async {
    try {
      final backupDirs = [
        getMaiBotBackupDirectory(),
        Directory('${RuntimeEnvir.homePath}/backups'),
      ];
      final seenPaths = <String>{};
      final fileEntries = <BackupEntry>[];

      for (final backupDir in backupDirs) {
        if (!await backupDir.exists()) continue;
        await for (final entity in backupDir.list()) {
          if (entity is File && entity.path.endsWith('.tar.gz')) {
            if (seenPaths.contains(entity.path)) continue;
            seenPaths.add(entity.path);
            try {
              final stat = await entity.stat();
              if (stat.size > 1024) {
                fileEntries.add(
                  BackupEntry(
                    file: entity,
                    modified: stat.modified,
                    sizeBytes: stat.size,
                  ),
                );
              }
            } catch (_) {}
          }
        }
      }

      fileEntries.sort((a, b) => b.modified.compareTo(a.modified));
      return fileEntries;
    } catch (e) {
      Log.e('异步扫描备份文件失败: $e', tag: 'BackupService');
      return [];
    }
  }

  /// 异步获取本地现有的所有有效备份文件（按修改时间倒序排列，最新的排在最前）
  static Future<List<File>> getAvailableBackupsAsync() async {
    final entries = await getAvailableBackupEntriesAsync();
    return entries.map((e) => e.file).toList();
  }

  /// 确保获取存储权限（支持 Android 11+ 所有文件权限与旧版存储权限），无法获取时降级使用内部目录
  static Future<bool> ensureStoragePermission() async {
    try {
      var manageStatus = await Permission.manageExternalStorage.status;
      if (manageStatus.isGranted) return true;

      var storageStatus = await Permission.storage.status;
      if (storageStatus.isGranted) return true;

      manageStatus = await Permission.manageExternalStorage.request();
      if (manageStatus.isGranted) return true;

      storageStatus = await Permission.storage.request();
      if (storageStatus.isGranted) return true;

      // 外部存储权限被拒时，确保应用内部备用备份目录可用
      final internalBackupDir = Directory('${RuntimeEnvir.homePath}/backups');
      if (!await internalBackupDir.exists()) {
        await internalBackupDir.create(recursive: true);
      }
      return await internalBackupDir.exists();
    } catch (e) {
      Log.w('请求存储权限异常: $e', tag: 'BackupService');
      return true;
    }
  }

  static final _botDataRe = RegExp(r'^(MaiBot/bots/[^/]+/data)(?:/|$)');
  static final _botConfigRe = RegExp(r'^(MaiBot/bots/[^/]+/config)(?:/|$)');
  static final _botPluginsRe = RegExp(r'^(MaiBot/bots/[^/]+/plugins)(?:/|$)');

  static Future<({
    bool hasData,
    bool hasConfig,
    bool hasPlugins,
    bool hasHost,
    Set<String> dataTargets,
    Set<String> configTargets,
    Set<String> pluginTargets,
    Set<String> hostTargets,
  })> _scanArchiveModules(File backupFile) async {
    final dataTargets = <String>{};
    final configTargets = <String>{};
    final pluginTargets = <String>{};
    final hostTargets = <String>{};

    final proc = await Process.run('${RuntimeEnvir.binPath}/busybox', [
      'tar',
      '-tzf',
      backupFile.path,
    ]);

    if (proc.exitCode == 0) {
      final lines = proc.stdout.toString().split('\n');
      for (final rawLine in lines) {
        final line = rawLine.trim();
        if (line.isEmpty) continue;
        if (line.startsWith('MaiBot/host/')) {
          hostTargets.add('MaiBot/host');
        }
        if (line.startsWith('MaiBot/data/')) {
          dataTargets.add('MaiBot/data');
        } else {
          final m = _botDataRe.firstMatch(line);
          if (m != null) dataTargets.add(m.group(1)!);
        }
        if (line.startsWith('MaiBot/config/')) {
          configTargets.add('MaiBot/config');
        } else {
          final m = _botConfigRe.firstMatch(line);
          if (m != null) configTargets.add(m.group(1)!);
        }
        if (line.startsWith('MaiBot/plugins/')) {
          pluginTargets.add('MaiBot/plugins');
        } else {
          final m = _botPluginsRe.firstMatch(line);
          if (m != null) pluginTargets.add(m.group(1)!);
        }
      }
    }

    return (
      hasData: dataTargets.isNotEmpty,
      hasConfig: configTargets.isNotEmpty,
      hasPlugins: pluginTargets.isNotEmpty,
      hasHost: hostTargets.isNotEmpty,
      dataTargets: dataTargets,
      configTargets: configTargets,
      pluginTargets: pluginTargets,
      hostTargets: hostTargets,
    );
  }

  /// 探测备份文件内部包含的具体模块（兼容传统根目录布局与 MaiBot 1.4.x `host/` + `bots/<id>/` 多实例布局）
  static Future<Map<String, bool>> inspectBackupContents(File backupFile) async {
    try {
      final scan = await _scanArchiveModules(backupFile);
      return {
        'data': scan.hasData,
        'config': scan.hasConfig,
        'plugins': scan.hasPlugins,
        'host': scan.hasHost,
      };
    } catch (e) {
      Log.w('解析备份目录结构异常: $e', tag: 'BackupService');
      return {'data': true, 'config': true, 'plugins': true, 'host': true};
    }
  }

  /// 执行备份操作
  static Future<bool> performBackup({
    bool showLoadingDialog = false,
    bool restoreService = true,
  }) async {
    final hasPermission = await ensureStoragePermission();
    if (!hasPermission) {
      Get.snackbar(
        '权限不足',
        '需要存储权限才能备份数据到手机存储',
        snackPosition: SnackPosition.BOTTOM,
        backgroundColor: Colors.orange,
        colorText: Colors.white,
        duration: const Duration(seconds: 3),
      );
      return false;
    }

    final maibotRoot = '${scripts.ubuntuPath}/root/MaiBot';
    final dataDir = Directory('$maibotRoot/data');
    final botsDir = Directory('$maibotRoot/bots');
    final hostDir = Directory('$maibotRoot/host');
    if (!await dataDir.exists() && !await botsDir.exists() && !await hostDir.exists()) {
      Get.snackbar(
        '备份失败',
        'MaiBot 数据目录不存在',
        snackPosition: SnackPosition.BOTTOM,
        backgroundColor: Colors.red,
        colorText: Colors.white,
      );
      return false;
    }

    final backupDir = getMaiBotBackupDirectory();
    if (!await backupDir.exists()) {
      await backupDir.create(recursive: true);
    }

    final now = DateTime.now();
    final timestamp =
        '${now.year}${now.month.toString().padLeft(2, '0')}${now.day.toString().padLeft(2, '0')}_${now.hour.toString().padLeft(2, '0')}${now.minute.toString().padLeft(2, '0')}${now.second.toString().padLeft(2, '0')}';

    final backupFileName = 'MaiBot-backup-$timestamp.tar.gz';
    final backupPath = '${backupDir.path}/$backupFileName';

    BuildContext? dialogContext;
    bool dialogDismissed = false;
    final canCloseDialog = false.obs;
    if (showLoadingDialog) {
      unawaited(
        showAppDialog<void>(
          barrierDismissible: false,
          builder: (ctx) {
            dialogContext = ctx;
            if (dialogDismissed) {
              canCloseDialog.value = true;
              WidgetsBinding.instance.addPostFrameCallback((_) {
                if (ctx.mounted) {
                  Navigator.of(ctx).pop();
                }
              });
            }
            return Obx(
              () => PopScope(
                canPop: canCloseDialog.value,
                child: const Center(
                  child: Card(
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.all(Radius.circular(16)),
                    ),
                    child: Padding(
                      padding: EdgeInsets.all(24.0),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          CircularProgressIndicator(),
                          SizedBox(height: 16),
                          Text('正在打包备份数据...', style: TextStyle(fontSize: 14)),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            );
          },
        ),
      );
    }

    void dismissDialog() {
      if (!showLoadingDialog || dialogDismissed) return;
      dialogDismissed = true;
      canCloseDialog.value = true;
      final ctx = dialogContext;
      dialogContext = null;
      if (ctx != null && ctx.mounted) {
        Navigator.of(ctx).pop();
      }
    }

    return await BackendProcessManager.runMaintenanceTransaction(
      autoRestart: restoreService,
      action: () async {
        try {
          final List<String> backupTargets = [];
          for (final rel in ['host', 'bots', 'data', 'config', 'plugins']) {
            final dir = Directory('$maibotRoot/$rel');
            if (await dir.exists()) {
              backupTargets.add('MaiBot/$rel');
            }
          }

          if (backupTargets.isEmpty) {
            dismissDialog();
            Get.snackbar(
              '备份失败',
              '未找到可备份的数据或配置目录',
              snackPosition: SnackPosition.BOTTOM,
              backgroundColor: Colors.red,
              colorText: Colors.white,
            );
            return false;
          }

          final result = await Process.run('${RuntimeEnvir.binPath}/busybox', [
            'tar',
            '-czf',
            backupPath,
            '--exclude=*/hello_world_plugin',
            '--exclude=*/__pycache__*',
            '--exclude=*/.pytest_cache*',
            '--exclude=*/data/cache*',
            '--exclude=*/data/prompt_imgs*',
            '--exclude=*/temp/*',
            '--exclude=*/logs/*',
            '--exclude=*.lock',
            '--exclude=MaiBot/host/control.json',
            '--exclude=*.log',
            '--exclude=*.tmp',
            '--exclude=*Crashpad*',
            '-C',
            '${scripts.ubuntuPath}/root',
            ...backupTargets,
          ]);

          dismissDialog();

          if (result.exitCode == 0) {
            final backupFile = File(backupPath);
            final fileSize = await backupFile.length();
            final fileSizeMB = (fileSize / 1024 / 1024).toStringAsFixed(2);

            Get.snackbar(
              '备份成功',
              '备份文件: $backupFileName\n大小: ${fileSizeMB}MB',
              snackPosition: SnackPosition.BOTTOM,
              duration: const Duration(seconds: 3),
            );
            Log.i('备份成功: $backupPath (${fileSizeMB}MB)', tag: 'BackupService');
            return true;
          } else {
            Get.snackbar(
              '备份失败',
              '错误: ${result.stderr}',
              snackPosition: SnackPosition.BOTTOM,
              backgroundColor: Colors.red,
              colorText: Colors.white,
            );
            Log.e('备份失败: ${result.stderr}', tag: 'BackupService');
            return false;
          }
        } catch (e) {
          dismissDialog();
          Get.snackbar(
            '备份失败',
            e.toString(),
            snackPosition: SnackPosition.BOTTOM,
            backgroundColor: Colors.red,
            colorText: Colors.white,
          );
          Log.e('备份异常: $e', tag: 'BackupService');
          return false;
        } finally {
          dismissDialog();
        }
      },
    );
  }

  /// 执行细粒度选择性备份恢复
  static Future<bool> performSelectiveRestore({
    required File backupFile,
    bool restoreData = true,
    bool restoreConfig = true,
    bool restorePlugins = true,
    bool restartService = true,
    bool showSnackbar = true,
  }) async {
    await ensureStoragePermission();

    if (!await backupFile.exists()) {
      if (showSnackbar) {
        Get.snackbar('恢复失败', '备份文件不存在', snackPosition: SnackPosition.BOTTOM);
      }
      return false;
    }

    Log.i('开始执行选择性备份恢复: ${backupFile.path}', tag: 'BackupService');
    return await BackendProcessManager.runMaintenanceTransaction(
      autoRestart: restartService,
      action: () async {
        try {
          final scan = await _scanArchiveModules(backupFile);
          final targetSet = <String>{
            if (restoreConfig) ...scan.hostTargets,
            if (restoreData) ...scan.dataTargets,
            if (restoreConfig) ...scan.configTargets,
            if (restorePlugins) ...scan.pluginTargets,
          };

          final extractTargets = targetSet.toList();

          if (extractTargets.isEmpty) {
            if (showSnackbar) {
              Get.snackbar('提示', '选定的模块在备份包中不存在或未选择任何模块',
                  snackPosition: SnackPosition.BOTTOM);
            }
            return true;
          }

          await Directory('${scripts.ubuntuPath}/root/MaiBot')
              .create(recursive: true);

          final args = [
            'tar',
            '-xzf',
            backupFile.path,
            '-C',
            '${scripts.ubuntuPath}/root',
            ...extractTargets,
          ];

          final res = await Process.run('${RuntimeEnvir.binPath}/busybox', args);
          if (res.exitCode == 0) {
            Log.i('选择性恢复成功: $extractTargets', tag: 'BackupService');
            if (showSnackbar) {
              Get.snackbar(
                '恢复成功',
                '已成功还原选定的数据与配置模块',
                snackPosition: SnackPosition.BOTTOM,
                duration: const Duration(seconds: 3),
              );
            }
            return true;
          } else {
            Log.e('恢复失败: ${res.stderr}', tag: 'BackupService');
            if (showSnackbar) {
              Get.snackbar('恢复失败', '解压文件失败: ${res.stderr}',
                  snackPosition: SnackPosition.BOTTOM);
            }
            return false;
          }
        } catch (e) {
          Log.e('恢复过程异常: $e', tag: 'BackupService');
          if (showSnackbar) {
            Get.snackbar('恢复异常', e.toString(),
                snackPosition: SnackPosition.BOTTOM);
          }
          return false;
        }
      },
    );
  }

  /// 显示备份恢复选择对话框（委托给 UI 层弹窗组件）
  static Future<void> showRestoreDialog({
    bool isInitialInstall = false,
    VoidCallback? onCompleted,
  }) async {
    await showBackupRestoreDialog(
      isInitialInstall: isInitialInstall,
      onCompleted: onCompleted,
    );
  }
}
