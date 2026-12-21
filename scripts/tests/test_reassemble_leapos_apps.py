import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).resolve().parents[1] / 'reassemble-leapos-apps.py'
SPEC = importlib.util.spec_from_file_location('reassemble', SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class ReconstructionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.received = self.root / 'received'
        self.received.mkdir()
        self.output = self.root / 'output'

    def tearDown(self):
        self.temp.cleanup()

    def part(self, data, index=0, changes=None, omit=(), corrupt=False, duplicate=False):
        source = '/system/priv-app/AppCenter/base.apk'
        identity = f'com.leapmotor.appcenter\n123\nbase_apk\n{source}\n{len(data)}\n42'
        payload = data[index * MODULE.PART_BYTES:(index + 1) * MODULE.PART_BYTES]
        manifest = dict(schema=1, type='leapos_app_part', artifactId=MODULE.digest(identity.encode()),
            packageName='com.leapmotor.appcenter', versionCode=123, kind='base_apk', name='base.apk',
            source=source, size=len(data), modified=42, sha256=MODULE.digest(data), part=index,
            parts=max(1, (len(data) + MODULE.PART_BYTES - 1) // MODULE.PART_BYTES),
            offset=index * MODULE.PART_BYTES, bytes=len(payload), partSha256=MODULE.digest(payload))
        manifest.update(changes or {})
        for key in omit:
            manifest.pop(key)
        with zipfile.ZipFile(self.received / f'part-{index}.zip', 'w') as archive:
            archive.writestr('manifest.json', json.dumps(manifest))
            archive.writestr('payload.bin', b'X' * len(payload) if corrupt else payload)
            if duplicate:
                archive.writestr('payload.bin', payload)

    def test_reconstructs_old_and_new_serializers_in_same_multipart_transfer(self):
        data = bytes(range(256)) * (MODULE.PART_BYTES // 256) + b'tail'
        self.part(data, 0, omit=('schema', 'type'))
        self.part(data, 1)
        with zipfile.ZipFile(self.received / 'ordinary.zip', 'w') as archive:
            archive.writestr('diagnostic.log', 'ordinary telemetry')
        item = MODULE.reconstruct([self.received], self.output)['artifacts'][0]
        self.assertEqual('complete', item['status'])
        self.assertEqual('com.leapmotor.appcenter', item['packageName'])
        self.assertEqual(data, (self.output / item['output']).read_bytes())

    def test_individually_omitted_default_fields_are_supported(self):
        for omitted in ('schema', 'type'):
            with self.subTest(omitted=omitted):
                self.part(b'actual content', omit=(omitted,))
                item = MODULE.reconstruct([self.received], self.output)['artifacts'][0]
                self.assertEqual(b'actual content', (self.output / item['output']).read_bytes())

    def test_missing_part_never_creates_partial_apk(self):
        self.part(b'A' * (MODULE.PART_BYTES + 5))
        item = MODULE.reconstruct([self.received], self.output)['artifacts'][0]
        self.assertEqual([1], item['missingParts'])
        self.assertFalse(list(self.output.rglob('*.apk')))

    def test_corruption_rejected_also_for_legacy_serializer(self):
        self.part(b'original', omit=('schema', 'type'), corrupt=True)
        with self.assertRaisesRegex(ValueError, 'checksum'):
            MODULE.reconstruct([self.received], self.output)

    def test_unknown_type_and_schema_are_errors_instead_of_silent_success(self):
        for changes in ({'type': 'unexpected'}, {'schema': 2}, {'schema': True}):
            with self.subTest(changes=changes):
                self.part(b'original', changes=changes)
                with self.assertRaisesRegex(ValueError, 'unsupported chunk'):
                    MODULE.reconstruct([self.received], self.output)

    def test_incomplete_legacy_manifest_is_rejected(self):
        self.part(b'original', omit=('schema', 'type', 'source'))
        with self.assertRaisesRegex(ValueError, 'incomplete chunk'):
            MODULE.reconstruct([self.received], self.output)

    def test_path_traversal_and_wrong_metadata_types_are_rejected(self):
        for changes in ({'name': '../escape.apk'}, {'packageName': 123}, {'source': []},
                        {'offset': True}, {'partSha256': 'a' * 64}):
            with self.subTest(changes=changes):
                self.part(b'original', changes=changes, omit=('schema', 'type'))
                with self.assertRaises(ValueError):
                    MODULE.reconstruct([self.received], self.output)

    def test_duplicate_zip_members_are_rejected(self):
        self.part(b'original', duplicate=True)
        with self.assertRaisesRegex(ValueError, 'duplicate chunk member'):
            MODULE.reconstruct([self.received], self.output)


if __name__ == '__main__':
    unittest.main()
