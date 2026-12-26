"""Exercise the optional software policy without changing the build machine."""
import importlib.util
from pathlib import Path
import shlex
import subprocess
import unittest
from unittest.mock import patch


FILES = Path(__file__).parent / 'files'
spec = importlib.util.spec_from_file_location('software', FILES / 'software.py')
software = importlib.util.module_from_spec(spec)
spec.loader.exec_module(software)


class DesktopApps(unittest.TestCase):
    def test_application_ids_and_fixed_arguments(self):
        menu = (FILES / 'icewm/menu').read_text()
        rows = [shlex.split(line) for line in menu.splitlines() if line.startswith('prog ')]
        names = {row[-1] for row in rows}
        self.assertEqual(names, set('files share terminal editor images archive tasks calculator apps software'.split()))
        script = (FILES / 'cordi-app').read_text()
        for row in rows:
            self.assertEqual(row[-2], '/usr/local/bin/cordi-app')
            self.assertIn(f'{row[-1]})', script)
        for args in ([], ['unknown'], ['files', '/tmp'], ['editor; true']):
            result = subprocess.run(['sh', str(FILES / 'cordi-app'), *args], capture_output=True)
            self.assertEqual(result.returncode, 2)

    def test_catalogue_filters_do_not_run_commands(self):
        with patch.object(subprocess, 'run') as run:
            self.assertTrue(software.visible('geany', '代码', False, set()))
            self.assertTrue(software.visible('geany', 'geaNY', True, {'geany'}))
            self.assertFalse(software.visible('geany', '', True, set()))
            self.assertFalse(software.visible('geany', '--install', False, set()))
            run.assert_not_called()

    def test_installed_means_fully_configured(self):
        with patch.object(subprocess, 'check_output', return_value=(
                'geany\tinstalled\nkrita\tunpacked\nmeld\tconfig-files\n')):
            self.assertEqual(software.packages_installed(), {'geany'})

    def test_transactions_are_scoped_to_optional_packages(self):
        for package in software.CATALOGUE:
            commands = software.transaction('install', package)
            self.assertEqual(commands[0][-1], 'update')
            self.assertEqual(commands[1][-2:], ['install', package])
            self.assertIn('--no-remove', commands[1])
            self.assertNotIn('-y', commands[1])
            self.assertEqual(software.transaction('remove', package),
                             [['/usr/bin/sudo', '-n', '/usr/bin/dpkg', '--remove', package]])
        for action, package in [('remove', 'bash'), ('upgrade', 'geany'), ('install', 'geany-'),
                                ('install', '-y'), ('install', 'meld git'), ('install', '')]:
            with self.assertRaises(ValueError):
                software.transaction(action, package)
