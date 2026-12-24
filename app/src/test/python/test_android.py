"""Tests for assets/setup/bin/android's display default and assets/setup/android-guard. Run: python3 -I
app/src/test/python/test_android.py (also run by AndroidCommandTest). Android's `am`, `input`, `monkey` and `cmd` and the
helper are stand-ins that print what they were given."""
import os
import shutil
import subprocess
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ANDROID = os.path.join(HERE, '../../main/assets/setup/bin/android')
GUARD = os.path.join(HERE, '../../main/assets/setup/android-guard')

STANDINS = {
    'am': '#!/bin/sh\necho "am $*"\n',
    'input': '#!/bin/sh\necho "input $*"\n',
    'monkey': '#!/bin/sh\necho "monkey $*"\n',
    # Android's `cmd package resolve-activity --brief`: a line about the match, then the component
    'cmd': '#!/bin/sh\ncase " $* " in *" resolve-activity "*" com.whatsapp "*) printf "priority=0 preferredOrder=0\\ncom.whatsapp/.home.ui.HomeActivity\\n" ;; *" resolve-activity "*) echo "No activity found" ;; *) echo "cmd $*" ;; esac\n',
    # droid-bridge's place: the helper runs the command's text in Android's shell, which gets nothing else
    'python3': '#!/bin/sh\nshift 2\nexec env -i PATH="$PATH" sh -c "$1"\n',
}


class DisplayDefault(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.base = tempfile.mkdtemp()
        for name, body in STANDINS.items():
            path = os.path.join(self.dir, name)
            with open(path, 'w') as f:
                f.write(body)
            os.chmod(path, 0o755)
        # The guard as the app installs it in the Linux (its first line names Android's sh, here this one's)
        guard = os.path.join(self.base, 'rootfs/usr/local/lib/droid/guard')
        os.makedirs(guard)
        with open(GUARD) as f:
            body = '#!/bin/sh\n' + f.read().split('\n', 1)[1].replace('/data/local/tmp/droid/vd', self.base + '/vd')
        for name in ('am', 'input', 'monkey', 'cmd'):
            with open(os.path.join(guard, name), 'w') as f:
                f.write(body)
            os.chmod(os.path.join(guard, name), 0o755)

    def tearDown(self):
        shutil.rmtree(self.dir)
        shutil.rmtree(self.base)

    def android(self, command, display='7', check=True):
        env = {'PATH': self.dir + ':/usr/bin:/bin', 'DROID_BRIDGE': '1', 'DROID_BASE': self.base}
        if display is not None:
            env['AGENT_DISPLAY'] = display
        r = subprocess.run(['sh', ANDROID, command], env=env, capture_output=True, text=True, timeout=10)
        if not check:
            return r
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout.strip()

    def test_apps_open_on_the_hidden_display(self):
        self.assertEqual(self.android('am start -n com.android.deskclock/.DeskClock'), 'am start --display 7 -n com.android.deskclock/.DeskClock')
        self.assertEqual(self.android('am start-activity -W -n a/.b'), 'am start-activity --display 7 -W -n a/.b')

    def test_taps_and_keys_go_to_the_hidden_display(self):
        self.assertEqual(self.android('input tap 10 20'), 'input -d 7 tap 10 20')
        self.assertEqual(self.android('input keyevent 66'), 'input -d 7 keyevent 66')
        # a source comes before -d
        self.assertEqual(self.android('input touchscreen swipe 1 2 3 4'), 'input touchscreen -d 7 swipe 1 2 3 4')

    def test_a_named_display_is_kept(self):
        self.assertEqual(self.android('am start --display 0 -n a/.b'), 'am start --display 0 -n a/.b')
        self.assertEqual(self.android('input -d 0 tap 1 2'), 'input -d 0 tap 1 2')
        self.assertEqual(self.android('input touchscreen -d 0 tap 1 2'), 'input touchscreen -d 0 tap 1 2')

    def test_only_a_real_option_names_a_display(self):
        self.assertEqual(self.android("am start -a X --es m 'say --display'"), 'am start --display 7 -a X --es m say --display')
        self.assertEqual(self.android("input text 'a -d b'"), 'input -d 7 text a -d b')

    def test_other_commands_and_the_agents_variables_are_untouched(self):
        self.assertEqual(self.android('am force-stop com.x'), 'am force-stop com.x')
        self.assertEqual(self.android('for s in 1 2; do input touchscreen tap $s $s; echo s=$s; done'),
                         'input touchscreen -d 7 tap 1 1\ns=1\ninput touchscreen -d 7 tap 2 2\ns=2')
        self.assertEqual(self.android('am start -n a/.b && input keyevent 66; echo rc=$?'), 'am start --display 7 -n a/.b\ninput -d 7 keyevent 66\nrc=0')

    def test_opening_an_app_with_monkey_lands_on_the_hidden_display(self):
        self.assertEqual(self.android('monkey -p com.whatsapp -c android.intent.category.LAUNCHER 1'),
                         'am start --display 7 -n com.whatsapp/.home.ui.HomeActivity')
        self.assertEqual(self.android('monkey --throttle 50 100'), 'monkey --throttle 50 100')  # not opening an app

    def test_a_script_or_shell_the_command_starts_is_guarded_too(self):
        # an agent's `android 'sh fill.sh'` once typed a whole form onto the owner's screen during a call
        script = os.path.join(self.base, 'fill.sh')
        with open(script, 'w') as f:
            f.write('input tap 561 286\ninput text hello\nam start -n a/.b\n')
        self.assertEqual(self.android('sh ' + script), 'input -d 7 tap 561 286\ninput -d 7 text hello\nam start --display 7 -n a/.b')
        self.assertEqual(self.android("sh -c 'input keyevent 66'"), 'input -d 7 keyevent 66')
        self.assertEqual(self.android("sh -c 'input -d 0 tap 1 2'"), 'input -d 0 tap 1 2')

    def test_cmd_input_and_cmd_activity_start_are_guarded(self):
        self.assertEqual(self.android('cmd input tap 1 2'), 'input -d 7 tap 1 2')
        self.assertEqual(self.android('cmd input touchscreen swipe 1 2 3 4'), 'input touchscreen -d 7 swipe 1 2 3 4')
        self.assertEqual(self.android('cmd input -d 0 tap 1 2'), 'cmd input -d 0 tap 1 2')
        self.assertEqual(self.android('cmd activity start -n a/.b'), 'am start --display 7 -n a/.b')
        self.assertEqual(self.android('cmd activity start --display 0 -n a/.b'), 'cmd activity start --display 0 -n a/.b')
        self.assertEqual(self.android('cmd notification post t x'), 'cmd notification post t x')

    def test_a_missing_guard_refuses_rather_than_reach_the_owners_screen(self):
        shutil.rmtree(os.path.join(self.base, 'rootfs'))
        r = self.android('input tap 1 2', check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, '')
        self.assertIn('missing', r.stderr)

    def test_outside_a_task_nothing_changes(self):
        self.assertEqual(self.android('input tap 1 2', display=None), 'input tap 1 2')
        self.assertEqual(self.android('am start -n a/.b', display='4; reboot'), 'am start -n a/.b')

    def android_13(self):
        """On Android 13, with hidden display 7's folder, where its helper takes taps. Returns the folder."""
        getprop = os.path.join(self.dir, 'getprop')
        with open(getprop, 'w') as f:
            f.write('#!/bin/sh\necho 33\n')
        os.chmod(getprop, 0o755)
        folder = os.path.join(self.base, 'vd/7')
        os.makedirs(folder)
        return folder

    def test_android_13s_touches_go_to_the_helper(self):
        folder = self.android_13()
        got = []

        def helper():
            while len(got) < 3:
                for name in os.listdir(folder):
                    if name.startswith('tap.'):
                        with open(os.path.join(folder, name)) as f:
                            got.append(f.read())
                        os.remove(os.path.join(folder, name))
                time.sleep(0.01)
        t = threading.Thread(target=helper, daemon=True)
        t.start()
        for command in ('input tap 5 6', 'input swipe 1 2 3 4 250', 'cmd input tap 7 8.5'):
            self.assertEqual(self.android(command), '')
        t.join(5)
        self.assertEqual(got, ['5 6\n', '1 2 3 4 250\n', '7 8.5\n'])

    def test_android_13s_keys_hold_the_focus_while_they_last(self):
        folder = self.android_13()
        with open(os.path.join(self.dir, 'input'), 'w') as f:
            f.write(f'#!/bin/sh\necho "input $* $(ls {folder})"\nexit 3\n')
        r = self.android("input text 'a b'", check=False)
        self.assertEqual((r.stdout.strip(), r.returncode), ('input -d 7 text a b keys', 3))
        self.assertEqual(os.listdir(folder), [])

    def test_android_13s_other_input_is_androids_own(self):
        self.android_13()
        self.assertEqual(self.android('input -d 0 tap 5 6'), 'input -d 0 tap 5 6')
        self.assertEqual(self.android('input tap here now'), 'input -d 7 tap here now')


if __name__ == '__main__':
    unittest.main()
