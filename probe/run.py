#!/usr/bin/env python3
"""Run the sidecar proof on an isolated emulator with both APKs already installed."""

import argparse
import json
import re
import shlex
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--serial', help='defaults to ANDROID_SERIAL or the only attached emulator')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--expected-xhtml', required=True, choices=['false', 'true'])
    parser.add_argument('--revision', help='optional expected full git SHA in the test APK BuildConfig')
    for key in ('x-url', 'x-title', 'h-url', 'h-title'):
        parser.add_argument('--' + key, required=True)
    args = parser.parse_args()
    adb = [args.adb] + (['-s', args.serial] if args.serial else [])
    package = 'ai.openclaw.app.debug'
    probe = 'ai.openclaw.app.XhtmlProof'
    test_runner = package + '.test/androidx.test.runner.AndroidJUnitRunner'
    output = args.out
    output.mkdir(exist_ok=True, parents=True)
    if any((output / name).exists() for name in ('xhtml.png', 'html.png', 'result.json')):
        parser.error('Use a fresh output folder for each run.')

    def shell(*command):
        return subprocess.check_output(adb + ['shell', shlex.join(command)], text=True, timeout=20).strip()

    if shell('getprop', 'ro.kernel.qemu') != '1':
        parser.error('Use a dedicated Android emulator; this probe resets only the emulator debug app.')
    print('Android', shell('getprop', 'ro.build.version.release'), shell('getprop', 'ro.product.model'), flush=True)
    if test_runner not in shell('pm', 'list', 'instrumentation'):
        parser.error('Install both :app:assemblePlayDebug and :app:assemblePlayDebugAndroidTest APKs first.')
    shell('am', 'force-stop', package)
    if shell('pm', 'clear', package) != 'Success':
        raise RuntimeError('Failed to reset the emulator debug app.')
    shell('input', 'keyevent', 'KEYCODE_WAKEUP')
    shell('wm', 'dismiss-keyguard')
    parameters = {
        'class': probe,
        'xUrl': args.x_url,
        'xTitle': args.x_title,
        'hUrl': args.h_url,
        'hTitle': args.h_title,
        'expectedXhtml': args.expected_xhtml,
    }
    command = ['am', 'instrument', '-w', '--no-window-animation']
    for name, value in parameters.items():
        command += ['-e', name, value]
    command.append(test_runner)
    completed = subprocess.run(adb + ['shell', shlex.join(command)], stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, timeout=210)
    report = completed.stdout
    (output / 'instrumentation.txt').write_text(report)
    print(report, flush=True)

    def retrieve(name):
        data = subprocess.run(adb + ['exec-out', 'run-as', package, 'cat', 'files/xhtml-proof/' + name],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20).stdout
        if name.endswith('.png') and not data.startswith(b'\x89PNG\r\n\x1a\n'):
            raise RuntimeError('Missing PNG: ' + name)
        if name.endswith('.xml') and b'<hierarchy' not in data:
            raise RuntimeError('Missing hierarchy: ' + name)
        if name.endswith('.json'):
            json.loads(data)
        (output / name).write_bytes(data)

    if completed.returncode or not re.search(r'(?m)^OK \(1 test\)\s*$', report):
        for name in ('failure.xml', 'failure.png', 'xhtml.png', 'html.png'):
            try:
                retrieve(name)
            except RuntimeError:
                pass
        raise SystemExit('Instrumentation failed; inspect the local diagnostics before publishing any evidence.')

    for name in ('xhtml.png', 'html.png', 'result.json'):
        retrieve(name)
    facts = json.loads((output / 'result.json').read_text())
    if args.revision and facts.get('revision') != args.revision:
        raise SystemExit(f'Expected revision {args.revision}, got {facts.get("revision")}')
    expected_x = args.x_title if args.expected_xhtml == 'true' else 'No preview available'
    if facts['xhtml'] != expected_x or facts['html'] != args.h_title:
        raise SystemExit('Unexpected captured preview result')
    print(json.dumps(facts, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
