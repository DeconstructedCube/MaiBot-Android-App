import 'dart:async';
import 'dart:convert';

import 'package:material_ui/material_ui.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'package:get/get.dart';
import '../../../../core/utils/app_log.dart';
import 'package:http/http.dart' as http;
import 'package:url_launcher/url_launcher.dart';

import '../../../../core/config/app_config.dart';
import '../../../../core/utils/app_dialog.dart';
import '../../../../core/utils/version_utils.dart';

/// 检查应用更新并展示更新/下载源对话框
class UpdateChecker {
  // 存储从GitHub API获取的原始下载URL
  String? _originalDownloadUrl;

  /// 检查更新：拉取最新版本、比较版本号并展示相应对话框
  Future<void> checkForUpdates() async {
    BuildContext? loadingDialogContext;
    bool dialogDismissed = false;
    void dismissLoadingDialog() {
      if (dialogDismissed) return;
      dialogDismissed = true;
      final ctx = loadingDialogContext;
      loadingDialogContext = null;
      if (ctx != null && ctx.mounted) {
        Navigator.of(ctx).pop();
      }
    }

    try {
      // 每次检查更新时重置原始URL
      _originalDownloadUrl = null;

      // 显示加载提示
      unawaited(
        showAppDialog<void>(
          barrierDismissible: false,
          builder: (ctx) {
            loadingDialogContext = ctx;
            if (dialogDismissed) {
              WidgetsBinding.instance.addPostFrameCallback((_) {
                if (ctx.mounted) {
                  Navigator.of(ctx).pop();
                }
              });
            }
            return const Center(child: CircularProgressIndicator());
          },
        ),
      );
      // 获取当前版本
      final currentVersion = await getAppVersion();

      // 使用镜像源获取最新版本信息
      final mirrors = [
        ...Config.githubApiMirrors.map((mirror) =>
            '$mirror/${Config.githubApi}${Config.githubReleasesPath}'),
        '${Config.githubApi}${Config.githubReleasesPath}',
      ];

      final releaseData = await _fetchLatestReleaseFast(mirrors);
      dismissLoadingDialog(); // 关闭加载提示

      if (releaseData == null) {
        Get.snackbar(
          '检查失败',
          '无法连接到更新服务器',
          snackPosition: SnackPosition.BOTTOM,
          backgroundColor: Colors.orange,
          colorText: Colors.white,
        );
        return;
      }

      // 解析最新版本号
      final latestVersion =
          (releaseData['tag_name'] as String?)?.replaceFirst('v', '') ?? '';
      final releaseNotes = releaseData['body'] as String? ?? '暂无更新说明';

      // 比较版本号
      if (compareVersions(latestVersion, currentVersion) > 0) {
        // 有新版本，显示更新对话框
        _showUpdateDialog(latestVersion, releaseNotes, releaseData);
      } else {
        Get.snackbar(
          '已是最新版本',
          '当前版本 $currentVersion 已是最新版本',
          snackPosition: SnackPosition.BOTTOM,
          duration: const Duration(seconds: 2),
        );
      }
    } catch (e) {
      dismissLoadingDialog(); // 关闭加载提示
      Log.e('检查更新失败: $e', tag: 'MaiBot');
      Get.snackbar(
        '检查失败',
        '检查更新时发生错误: $e',
        snackPosition: SnackPosition.BOTTOM,
        backgroundColor: Colors.red,
        colorText: Colors.white,
      );
    }
  }

  Future<Map<String, dynamic>?> _fetchLatestReleaseFast(List<String> urls) async {
    if (urls.isEmpty) return null;
    final client = http.Client();
    final completer = Completer<Map<String, dynamic>?>();
    int remaining = urls.length;

    for (final url in urls) {
      unawaited(() async {
        try {
          final response = await client.get(
            Uri.parse(url),
            headers: {'Accept': 'application/vnd.github.v3+json'},
          ).timeout(const Duration(seconds: 5));

          if (response.statusCode == 200) {
            final parsed = jsonDecode(response.body);
            if (parsed is Map<String, dynamic> && !completer.isCompleted) {
              completer.complete(parsed);
              return;
            }
          }
        } catch (e) {
          if (!completer.isCompleted) {
            Log.w('镜像源 $url 请求失败: $e', tag: 'MaiBot');
          }
        } finally {
          remaining--;
          if (remaining == 0 && !completer.isCompleted) {
            completer.complete(null);
          }
        }
      }());
    }

    try {
      return await completer.future;
    } finally {
      client.close();
    }
  }

  // 显示更新对话框
  void _showUpdateDialog(
      String version, String releaseNotes, Map<String, dynamic> releaseData) {
    showAppDialog<void>(
      builder: (context) {
          final theme = Theme.of(context);
          final colorScheme = theme.colorScheme;

          return Dialog(
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 500, maxHeight: 560),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(20, 18, 12, 14),
                    child: Row(
                      children: [
                        Container(
                          padding: const EdgeInsets.all(8),
                          decoration: BoxDecoration(
                            color: colorScheme.primaryContainer,
                            borderRadius: BorderRadius.circular(12),
                          ),
                          child: Icon(Icons.new_releases_rounded, color: colorScheme.onPrimaryContainer, size: 22),
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          child: Text(
                            '发现新版本 v$version',
                            style: const TextStyle(
                              fontSize: 18,
                              fontWeight: FontWeight.bold,
                            ),
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.close_rounded),
                          onPressed: () => Navigator.of(context).pop(),
                        ),
                      ],
                    ),
                  ),
                  const Divider(height: 1),
                  Expanded(
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.all(20.0),
                      child: MarkdownBody(
                        data: releaseNotes,
                        styleSheet: MarkdownStyleSheet(
                          h1: TextStyle(fontSize: 20, fontWeight: FontWeight.bold, color: colorScheme.onSurface),
                          h2: TextStyle(fontSize: 17, fontWeight: FontWeight.bold, color: colorScheme.onSurface),
                          h3: TextStyle(fontSize: 15, fontWeight: FontWeight.bold, color: colorScheme.onSurface),
                          p: TextStyle(fontSize: 14, color: colorScheme.onSurface, height: 1.45),
                          listBullet: TextStyle(fontSize: 14, color: colorScheme.primary),
                        ),
                      ),
                    ),
                  ),
                  const Divider(height: 1),
                  Padding(
                    padding: const EdgeInsets.all(16.0),
                    child: Row(
                      mainAxisAlignment: MainAxisAlignment.end,
                      children: [
                        TextButton(
                          onPressed: () => Navigator.of(context).pop(),
                          child: const Text('稍后再说'),
                        ),
                        const SizedBox(width: 8),
                        FilledButton(
                          onPressed: () {
                            Navigator.of(context).pop();
                            _showDownloadSourceDialog(releaseData);
                          },
                          child: const Text('去下载'),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          );
      },
    );
  }

  // 显示下载源选择对话框
  void _showDownloadSourceDialog(Map<String, dynamic> releaseData) {
    // 如果还没有保存原始URL，从releaseData中构造
    if (_originalDownloadUrl == null) {
      final assets = releaseData['assets'] as List?;
      final tagName = releaseData['tag_name'] as String?;

      if (tagName == null || assets == null) {
        Get.snackbar(
          '下载失败',
          '未找到版本信息',
          snackPosition: SnackPosition.BOTTOM,
          backgroundColor: Colors.red,
          colorText: Colors.white,
        );
        return;
      }

      // 查找APK文件名
      String? apkFileName;
      for (final asset in assets) {
        final name = asset['name'] as String? ?? '';
        if (name.endsWith('.apk')) {
          apkFileName = name;
          break;
        }
      }

      if (apkFileName == null) {
        Get.snackbar(
          '下载失败',
          '未找到可下载的APK文件',
          snackPosition: SnackPosition.BOTTOM,
          backgroundColor: Colors.red,
          colorText: Colors.white,
        );
        return;
      }

      // 直接构造GitHub原始下载链接，避免使用可能被镜像站污染的URL
      _originalDownloadUrl =
          '${Config.githubDownloadBase}/$tagName/$apkFileName';
    }

    // 使用原始URL构建各个镜像源的下载链接
    final sources = [
      ...Config.downloadMirrors.map((mirror) => {
            'name': mirror['name']!,
            'icon':
                mirror['icon'] == 'speed' ? Icons.speed : Icons.cloud_download_rounded,
            'url': '${mirror['url']}/$_originalDownloadUrl',
          }),
      {
        'name': 'GitHub 官方直连',
        'icon': Icons.cloud_download_rounded,
        'url': _originalDownloadUrl!,
        'description': '直接从 GitHub 服务器下载',
      },
    ];

    showAppDialog<void>(
      builder: (context) {
          final theme = Theme.of(context);
          final colorScheme = theme.colorScheme;

          return AlertDialog(
            icon: const Icon(Icons.cloud_download_rounded, size: 28),
            title: const Text('选择下载源'),
            content: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '请选择适合您网络环境的下载镜像源',
                  style: TextStyle(fontSize: 13, color: colorScheme.onSurfaceVariant),
                ),
                const SizedBox(height: 14),
                ...sources.map((source) {
                  return ListTile(
                    shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
                    leading: Container(
                      padding: const EdgeInsets.all(8),
                      decoration: BoxDecoration(
                        color: colorScheme.primaryContainer.withValues(alpha: 0.6),
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Icon(source['icon'] as IconData, size: 20, color: colorScheme.onPrimaryContainer),
                    ),
                    title: Text(source['name'] as String, style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 14)),
                    subtitle: source['description'] != null
                        ? Text(
                            source['description'] as String,
                            style: TextStyle(fontSize: 12, color: colorScheme.onSurfaceVariant),
                          )
                        : null,
                    onTap: () {
                      unawaited(() async {
                        final url = source['url'] as String;
                        final uri = Uri.parse(url);

                        if (await canLaunchUrl(uri)) {
                          await launchUrl(uri, mode: LaunchMode.externalApplication);
                          if (context.mounted) {
                            Navigator.of(context).pop();
                          }
                        } else {
                          Get.snackbar(
                            '打开失败',
                            '无法打开浏览器',
                            snackPosition: SnackPosition.BOTTOM,
                            backgroundColor: Colors.red,
                            colorText: Colors.white,
                          );
                        }
                      }());
                    },
                  );
                }),
              ],
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.of(context).pop(),
                child: const Text('取消'),
              ),
            ],
          );
      },
    );
  }
}
