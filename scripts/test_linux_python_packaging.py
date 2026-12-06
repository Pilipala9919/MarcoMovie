"""Unit tests for the pinned Linux CPython runtime used by Python sources."""
from __future__ import annotations

import hashlib
import io
from pathlib import Path
import stat
import sys
import tarfile
import tempfile
import unittest
from unittest import mock
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import prepare_linux_python_runtime as plpr


def _make_tarball(path: Path, entries: dict[str, tuple[bytes, int]]) -> str:
    """Write a .tar.gz holding a single top-level ``python/`` tree."""
    with tarfile.open(path, 'w:gz') as archive:
        for name, (data, mode) in entries.items():
            info = tarfile.TarInfo('python/' + name)
            info.size = len(data)
            info.mode = mode
            archive.addfile(info, io.BytesIO(data))
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_zip(path: Path, entries: dict[str, bytes]) -> str:
    with zipfile.ZipFile(path, 'w') as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return hashlib.sha256(path.read_bytes()).hexdigest()


class LinuxPythonPackagingTests(unittest.TestCase):
    def test_manifest_pins_relocatable_runtime_and_target_packages(self):
        self.assertTrue(plpr.RUNTIME['version'].startswith('3.11.'))
        self.assertEqual(plpr.RUNTIME['license'], 'PSF-2.0')
        self.assertIn('astral-sh/python-build-standalone/releases/download/', plpr.RUNTIME['url'])
        self.assertIn('x86_64-unknown-linux-gnu-install_only_stripped', plpr.RUNTIME['filename'])
        self.assertRegex(plpr.RUNTIME['sha256'], r'^[0-9a-f]{64}$')

        expected_packages = {
            'requests',
            'urllib3',
            'certifi',
            'idna',
            'charset-normalizer',
            'beautifulsoup4',
            'soupsieve',
            'pyquery',
            'cssselect',
            'pycryptodome',
            'lxml',
        }
        names = {item['name'] for item in plpr.WHEELS}
        self.assertTrue(expected_packages.issubset(names))
        for wheel in plpr.WHEELS:
            self.assertTrue(wheel['url'].startswith('https://files.pythonhosted.org/'), wheel['name'])
            self.assertRegex(wheel['sha256'], r'^[0-9a-f]{64}$', wheel['name'])
            self.assertTrue(wheel['filename'].endswith('.whl'), wheel['filename'])
            if wheel['name'] == 'lxml':
                self.assertIn('cp311-cp311-manylinux', wheel['filename'])
            elif wheel['name'] == 'pycryptodome':
                self.assertIn('manylinux', wheel['filename'])

    def test_candidate_urls_fall_back_to_chinese_mirrors(self):
        url = 'https://files.pythonhosted.org/packages/aa/bb/sample-1.0.0-py3-none-any.whl'
        candidates = plpr.candidate_urls(url)
        self.assertEqual(candidates[0], url)
        self.assertIn('https://pypi.tuna.tsinghua.edu.cn/packages/aa/bb/sample-1.0.0-py3-none-any.whl', candidates)
        self.assertIn('https://mirrors.aliyun.com/pypi/packages/aa/bb/sample-1.0.0-py3-none-any.whl', candidates)
        # Non-PyPI URLs are never rewritten.
        self.assertEqual(plpr.candidate_urls(plpr.RUNTIME['url']), [plpr.RUNTIME['url']])

    def test_sha256_mismatch_rejects_tampered_download_and_cached_artifact(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp) / 'cache'

            def tampered_downloader(_url: str, partial_path: Path):
                partial_path.write_bytes(b'corrupted-payload')

            with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                plpr.fetch_pinned_artifact(
                    'https://files.pythonhosted.org/fake.whl',
                    'fake.whl',
                    'a' * 64,
                    cache,
                    downloader=tampered_downloader,
                )
            self.assertFalse((cache / 'fake.whl.partial').exists())
            self.assertTrue((cache / 'fake.whl').exists())

            with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                plpr.fetch_pinned_artifact(
                    'https://files.pythonhosted.org/fake.whl',
                    'fake.whl',
                    'a' * 64,
                    cache,
                    downloader=lambda *_args: self.fail('Should not redownload over tampered cache'),
                )

    def test_prepare_unwraps_python_dir_prunes_and_caches(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures = root / 'fixtures'
            fixtures.mkdir()
            cache = root / 'cache'
            dest1 = root / 'bundle' / 'data' / 'python'
            dest2 = root / 'out2' / 'python'
            host_src = root / 'host_src'
            host_src.mkdir()
            (host_src / 'desktop_runner.py').write_text('# runner stub\n', encoding='utf-8')
            (host_src / 'helper_shim.py').write_text('# helper stub\n', encoding='utf-8')
            (host_src / 'README.md').write_text('not copied\n', encoding='utf-8')

            runtime_tar = fixtures / 'runtime.tar.gz'
            runtime_sha = _make_tarball(runtime_tar, {
                'bin/python3': (b'#!/bin/sh\nexit 0\n', 0o755),
                'bin/python3.11': (b'#!/bin/sh\nexit 0\n', 0o755),
                'bin/pip3': (b'#!/bin/sh\nexit 0\n', 0o755),
                'lib/python3.11/site-packages/README.txt': (b'stub\n', 0o644),
                'lib/python3.11/tkinter/__init__.py': (b'stub\n', 0o644),
                'lib/libpython3.11.so': (b'stub\n', 0o644),
                'include/python3.11/Python.h': (b'stub\n', 0o644),
                'lib/python3.11/site-packages/pip/__init__.py': (b'stub\n', 0o644),
            })

            wheel_zip = fixtures / 'sample-1.0.0-py3-none-any.whl'
            wheel_sha = _make_zip(wheel_zip, {
                'sample/__init__.py': b'VALUE = 1\n',
                'sample-1.0.0.data/purelib/sample_extra.py': b'EXTRA = 2\n',
            })

            runtime_meta = {
                'name': 'cpython-linux-x86_64',
                'version': '3.11.18',
                'filename': runtime_tar.name,
                'url': 'https://github.com/astral-sh/python-build-standalone/releases/download/x/' + runtime_tar.name,
                'sha256': runtime_sha,
                'license': 'PSF-2.0',
            }
            wheels_meta = (
                {
                    'name': 'sample',
                    'version': '1.0.0',
                    'filename': wheel_zip.name,
                    'url': 'https://files.pythonhosted.org/' + wheel_zip.name,
                    'sha256': wheel_sha,
                },
            )

            downloads = []

            def fake_downloader(url: str, partial_path: Path):
                downloads.append(url)
                src = runtime_tar if url.endswith('.tar.gz') else wheel_zip
                partial_path.write_bytes(src.read_bytes())

            with mock.patch.object(plpr, 'RUNTIME', runtime_meta), mock.patch.object(plpr, 'WHEELS', wheels_meta):
                plpr.prepare(dest1, cache_dir=cache, host_source_dir=host_src, downloader=fake_downloader)
                self.assertEqual(len(downloads), 2)

                plpr.prepare(
                    dest2,
                    cache_dir=cache,
                    host_source_dir=host_src,
                    downloader=lambda u, _p: self.fail(f'Unexpected network download on cache hit: {u}'),
                )

            for out in (dest1, dest2):
                # The archive's top-level python/ directory becomes destination.
                self.assertTrue((out / 'bin/python3').is_file())
                self.assertFalse((out / 'python').exists())
                self.assertTrue((out / 'bin/python3').stat().st_mode & stat.S_IXUSR)
                self.assertTrue((out / 'lib/python3.11/site-packages/sample/__init__.py').is_file())
                self.assertTrue((out / 'lib/python3.11/site-packages/sample_extra.py').is_file())
                self.assertTrue((out / 'lib/python3.11/site-packages/sitecustomize.py').is_file())
                self.assertIn('Cryptodome', (out / 'lib/python3.11/site-packages/sitecustomize.py').read_text(encoding='utf-8'))
                # Interactive/install-only trees are pruned.
                self.assertFalse((out / 'bin/pip3').exists())
                self.assertFalse((out / 'lib/python3.11/tkinter').exists())
                self.assertFalse((out / 'lib/libpython3.11.so').exists())
                self.assertFalse((out / 'include').exists())
                self.assertFalse((out / 'lib/python3.11/site-packages/pip').exists())
                self.assertEqual(
                    (out / 'marco_host/desktop_runner.py').read_text(encoding='utf-8'),
                    '# runner stub\n',
                )
                self.assertEqual(
                    (out / 'marco_host/helper_shim.py').read_text(encoding='utf-8'),
                    '# helper stub\n',
                )
                self.assertFalse((out / 'marco_host/README.md').exists())

    def test_unsafe_tar_members_are_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            evil = root / 'evil.tar.gz'
            with tarfile.open(evil, 'w:gz') as archive:
                info = tarfile.TarInfo('../../escaped.txt')
                info.size = 5
                archive.addfile(info, io.BytesIO(b'pwned'))
            with self.assertRaisesRegex(ValueError, 'Unsafe archive path'):
                plpr._safe_extract_tar(evil, root / 'target')
            self.assertFalse((root / 'escaped.txt').exists())

            escaping_link = root / 'link.tar.gz'
            with tarfile.open(escaping_link, 'w:gz') as archive:
                info = tarfile.TarInfo('python/bin/python3')
                info.type = tarfile.SYMTYPE
                info.linkname = '../../../etc/passwd'
                archive.addfile(info)
            with self.assertRaisesRegex(ValueError, 'Unsafe archive link'):
                plpr._safe_extract_tar(escaping_link, root / 'target2')

    def test_verify_runtime_requires_interpreter_and_runner(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                plpr.verify_runtime(Path(tmp))


if __name__ == '__main__':
    unittest.main()
