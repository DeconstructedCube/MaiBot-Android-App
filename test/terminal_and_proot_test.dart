import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:maibot_android/core/utils/runtime_envir.dart';
import 'package:maibot_android/core/services/proot_runner.dart';
import 'package:maibot_android/ui/controllers/terminal_tab_manager.dart';

void main() {
  group('TerminalTabManager.transformKeyInput', () {
    test('transforms CTRL+char and CTRL+arrow and resets sticky modifier', () {
      final manager = TerminalTabManager();

      manager.isCtrlActive.value = true;
      expect(manager.transformKeyInput('c'), '\x03');
      expect(manager.isCtrlActive.value, isFalse);

      manager.isCtrlActive.value = true;
      expect(manager.transformKeyInput('\x1b[A'), '\x1b[1;5A');
      expect(manager.isCtrlActive.value, isFalse);

      manager.isCtrlActive.value = true;
      expect(manager.transformKeyInput('\x1b[D'), '\x1b[1;5D');
      expect(manager.isCtrlActive.value, isFalse);
    });

    test('transforms ALT and SHIFT modifiers cleanly', () {
      final manager = TerminalTabManager();

      manager.isAltActive.value = true;
      expect(manager.transformKeyInput('x'), '\x1bx');
      expect(manager.isAltActive.value, isFalse);

      manager.isAltActive.value = true;
      expect(manager.transformKeyInput('\x1b[C'), '\x1b[1;3C');
      expect(manager.isAltActive.value, isFalse);

      manager.isShiftActive.value = true;
      expect(manager.transformKeyInput('a'), 'A');
      expect(manager.isShiftActive.value, isFalse);
    });
  });

  group('ProotRunner', () {
    test('builds proot env and args cleanly with temp RuntimeEnvir', () {
      final tmp = Directory.systemTemp.createTempSync('maibot_proot_test_');
      try {
        RuntimeEnvir.initEnvirFromMap({
          'BIN': '${tmp.path}/bin',
          'TMP': '${tmp.path}/tmp',
          'HOME': '${tmp.path}/home',
          'USR': '${tmp.path}/usr',
          'FILES': tmp.path,
          'DATA': tmp.path,
          'CONFIG': tmp.path,
          'PATH': '/usr/bin:/bin',
        });

        final env = ProotRunner.getProotEnv();
        expect(env['HOME'], '/root');
        expect(env['TMPDIR'], '/tmp');
        expect(env['MAIBOT_LEGACY_0X_UPGRADE_CONFIRMED'], '1');

        final hostEnv = ProotRunner.getHostEnv(
          extraEnv: {'MAIBOT_PROC_ROLE': 'test_runner'},
        );
        expect(hostEnv['TMPDIR'], '${tmp.path}/tmp');
        expect(hostEnv['MAIBOT_PROC_ROLE'], 'test_runner');
        expect(ProotRunner.binaryPath, '${tmp.path}/bin/chroot-ng');

        final rootfsDir = Directory(
          '${tmp.path}/usr/var/lib/proot-distro/installed-rootfs/ubuntu/root/MaiBot',
        )..createSync(recursive: true);
        expect(rootfsDir.existsSync(), isTrue);

        final args = ProotRunner.buildProotArgs(
          scriptCommand: 'echo ok',
          workingDir: '/root/MaiBot',
          isInteractive: false,
        );
        expect(args, containsAllInOrder(['-u', '-l', '--shared-proc']));
        expect(args, containsAllInOrder(['-w', '/root/MaiBot']));
        expect(
          args,
          containsAllInOrder([
            '${tmp.path}/usr/var/lib/proot-distro/installed-rootfs/ubuntu',
            '/bin/sh',
            '-c',
          ]),
        );
        expect(args, contains('-E'));
        expect(args, contains('MAIBOT_LEGACY_0X_UPGRADE_CONFIRMED=1'));
        expect(args.last, contains('cd /root/MaiBot'));
        expect(args.last, contains('echo ok'));

        final interactiveArgs = ProotRunner.buildProotArgs(isInteractive: true);
        expect(interactiveArgs, contains('-R'));
        expect(interactiveArgs.last, contains('shopt -s checkwinsize'));
      } finally {
        tmp.deleteSync(recursive: true);
      }
    });
  });
}
