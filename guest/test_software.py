"""Exercise the optional software policy without changing the build machine."""
from contextlib import redirect_stdout
from email.utils import formatdate
import importlib.util
from io import StringIO
from pathlib import Path
import shlex
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import call, patch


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

    def test_only_curated_graphical_programs_get_an_open_button(self):
        for package in software.CATALOGUE:
            self.assertTrue(software.launch_command(package)[0].startswith('/usr/bin/'))
        self.assertEqual(software.launch_command('libreoffice-writer'), ['/usr/bin/libreoffice', '--writer'])
        self.assertEqual(software.launch_command('geany'), ['/usr/bin/geany'])
        for name in ('tree', 'firefox-esr --private-window', 'bash', 'libreoffice-foo'):
            with self.assertRaises(ValueError):
                software.launch_command(name)

    def test_installed_means_fully_configured(self):
        with patch.object(subprocess, 'check_output', return_value=(
                'geany\tinstalled\nkrita\tunpacked\nmeld\tconfig-files\n')):
            self.assertEqual(software.packages_installed(), {'geany'})

    def test_external_install_during_scan_reloads_the_package_database(self):
        with patch.object(software, 'status_version', side_effect=[1, 2, 2, 2]), \
                patch.object(software, 'packages_installed', side_effect=[set(), {'geany'}]) as scan:
            self.assertEqual(software.read_installed(), (2, {'geany'}))
            self.assertEqual(scan.call_count, 2)
        with patch.object(software, 'status_version', side_effect=[1, 2, 3, 4]), \
                patch.object(software, 'packages_installed', return_value=set()):
            with self.assertRaises(OSError):
                software.read_installed()

    def test_repository_lookup_is_bounded_and_uses_literal_package_names(self):
        listing = '\n'.join([f'test{i}' for i in range(60)] +
                            ['test;id', 'test/', 'test+', 'unknown', 'test-', 'test0'])
        with patch.object(subprocess, 'check_output', return_value=listing) as query:
            matches = software.lookup('tes')
            self.assertEqual(len(matches), 32)
            self.assertTrue(all(p[4:].isdigit() for p in matches))
            self.assertEqual(query.call_args.args[0][-2:], ['--', 'tes'])
            for invalid in ['', '-', 'test;id', '/tmp/test', '*', '--option', 'a', 'x'*65]:
                with self.assertRaises(ValueError):
                    software.lookup(invalid)
            query.assert_called_once()

    @patch.object(software, 'indexes_fresh', lambda: True)
    def test_unlisted_installs_require_an_exact_archive_candidate(self):
        with patch.object(subprocess, 'check_output', return_value='Package: tree\nFilename: pool/tree.deb\n'):
            command, = software.transaction('source', 'tree')
            self.assertEqual(command[-3:], ['install', '--', 'tree'])
            self.assertIn('--no-remove', command)
            for invalid in ['other', 'tree-', 'tree+', 'tree && echo', '--fix', 'tree=', '../tree.deb']:
                with self.assertRaises(ValueError):
                    software.transaction('source', invalid)
            with self.assertRaises(ValueError):
                software.transaction('remove', 'tree')
        with patch.object(subprocess, 'check_output', return_value='Package: tree\n'):
            with self.assertRaises(ValueError):
                software.transaction('source', 'tree')
        self.assertEqual(software.transaction('update', 'index'), [software.UPDATE])

    @patch.object(software, 'indexes_fresh', lambda: False)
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


class IndexCache(unittest.TestCase):
    """Use an isolated APT tree. No test runs apt-get or installs software."""
    started = 1_800_000_000

    def setUp(self):
        root = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.multiple(software, APT_CONFIG=root / 'apt', LISTS=root / 'lists',
                                         STAMP=root / 'cache/apt-update-v1'))
        self.clock = self.enterContext(patch.object(software.time, 'time', return_value=self.started))
        self.run = self.enterContext(patch.object(subprocess, 'run'))
        self.output = self.enterContext(redirect_stdout(StringIO()))
        (software.APT_CONFIG / 'sources.list.d').mkdir(parents=True)
        (software.APT_CONFIG / 'apt.conf.d').mkdir()
        self.source = software.APT_CONFIG / 'sources.list'
        self.source.write_text('deb https://example.org/debian trixie main\n')
        software.LISTS.mkdir()
        self.release = software.LISTS / 'trixie_InRelease'
        self.release.write_text('Suite: stable\n')
        self.packages = software.LISTS / 'trixie_main_binary-arm64_Packages.lz4'
        self.packages.write_bytes(b'index')

    def test_manual_update_then_two_installs_share_an_index(self):
        software.execute_transaction('update', 'index')
        update = software.UPDATE
        self.assertEqual(update, ['/usr/bin/sudo', '-n', '/usr/bin/apt-get', '-o',
                                  'APT::Update::Error-Mode=any', '-o', 'Acquire::Languages=zh_CN,zh', 'update'])
        (software.LISTS / 'lock').touch()
        (software.LISTS / 'partial').mkdir()
        self.clock.return_value += 120
        with patch.object(subprocess, 'check_output', return_value='Package: tree\nFilename: pool/tree.deb\n'):
            software.execute_transaction('source', 'tree')
        software.execute_transaction('install', 'geany')
        install = software.APT + ['--no-install-recommends', '--no-remove', 'install']
        self.assertEqual(self.run.call_args_list, [call(update, check=True),
                                                   call(install + ['--', 'tree'], check=True),
                                                   call(install + ['geany'], check=True)])
        self.assertEqual(self.output.getvalue().count('复用已验证的本地索引'), 2)
        self.assertFalse(software.indexes_fresh(since=self.clock.return_value))
        software.execute_transaction('update', 'index')
        self.run.assert_called_with(update, check=True)
        self.assertTrue(software.indexes_fresh(since=self.clock.return_value))

    def test_ttl_and_reversed_clock(self):
        software.update_indexes()
        self.clock.return_value += 6 * 3600 - 1
        self.assertTrue(software.indexes_fresh())
        self.clock.return_value += 1
        self.assertFalse(software.indexes_fresh())
        self.clock.return_value = self.started - 1
        self.assertFalse(software.indexes_fresh())

    def test_earliest_release_expiry_wins_even_before_the_ttl(self):
        early = software.LISTS / 'security_InRelease'
        early.write_text('Valid-Until: ' + formatdate(self.started + 60, usegmt=True) + '\n')
        later = software.LISTS / 'updates_Release'
        later.write_text('Valid-Until: ' + formatdate(self.started + 120, usegmt=True) + '\n')
        software.update_indexes()
        self.assertTrue(software.indexes_fresh())
        self.clock.return_value += 60
        self.assertFalse(software.indexes_fresh())
        early.write_text('Valid-Until: unknown\n')
        software.update_indexes()
        self.assertFalse(software.indexes_fresh())

    def test_changes_to_sources_lists_or_apt_configuration_invalidate_cache(self):
        for path in (self.source, software.APT_CONFIG / 'sources.list.d/additional.sources',
                     software.APT_CONFIG / 'apt.conf.d/90cordihost', self.release, self.packages):
            with self.subTest(path=path):
                software.update_indexes()
                self.assertTrue(software.indexes_fresh())
                path.write_bytes(b'changed')
                self.assertFalse(software.indexes_fresh())
        software.update_indexes()
        self.packages.unlink()
        self.assertEqual(software.transaction('install', 'geany')[0], software.UPDATE)
        with self.assertRaises(ValueError):
            software.execute_transaction('install', 'geany')
        self.run.assert_called_with(software.UPDATE, check=True)

    def test_changed_sources_during_update_block_install(self):
        self.run.side_effect = lambda *args, **kwargs: self.source.unlink()
        with self.assertRaises(ValueError):
            software.execute_transaction('install', 'geany')
        self.run.assert_called_once_with(software.UPDATE, check=True)
        self.assertFalse(software.indexes_fresh())

    def test_stale_source_package_checked_again_after_refresh(self):
        with patch.object(subprocess, 'check_output', side_effect=['Package: tree\nFilename: tree.deb\n', '']):
            with self.assertRaises(ValueError):
                software.execute_transaction('source', 'tree')
        self.run.assert_called_once_with(software.UPDATE, check=True)

    def test_failed_manual_update_cannot_reuse_a_previous_success(self):
        software.update_indexes()
        self.run.side_effect = subprocess.CalledProcessError(100, software.UPDATE)
        with self.assertRaises(subprocess.CalledProcessError):
            software.execute_transaction('update', 'index')
        self.assertFalse(software.indexes_fresh())
        with self.assertRaises(subprocess.CalledProcessError):
            software.execute_transaction('install', 'geany')
        self.assertEqual(self.run.call_args_list, [call(software.UPDATE, check=True)] * 3)

    def test_declined_install_is_never_replayed(self):
        software.update_indexes()
        self.run.reset_mock()
        self.run.side_effect = subprocess.CalledProcessError(1, 'install')
        with self.assertRaises(subprocess.CalledProcessError):
            software.execute_transaction('install', 'geany')
        self.run.assert_called_once()
        self.assertEqual(self.run.call_args.args[0][-2:], ['install', 'geany'])
        self.assertEqual(software.transaction('install', 'geany')[0], software.UPDATE)

    def test_corrupt_or_unwritable_cache_does_not_block_install(self):
        software.STAMP.parent.mkdir()
        software.STAMP.write_bytes(b'\xff')
        self.assertFalse(software.indexes_fresh())
        software.STAMP.unlink()
        software.STAMP.mkdir()
        software.execute_transaction('install', 'geany')
        self.assertEqual(self.run.call_args.args[0][-2:], ['install', 'geany'])
        self.assertFalse(software.indexes_fresh())
        self.assertEqual(list(software.STAMP.parent.iterdir()), [software.STAMP])
