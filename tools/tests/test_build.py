import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import build
import sdk

RECIPE = {'mixins': {'x.mixins.json': 'contour/mixin'}, 'forbidden': ('contour/other/',)}


class ArchiveTest(unittest.TestCase):
    def test_same_members_give_the_same_bytes_in_any_order(self):
        members = {'contour/B.class': b'two', 'META-INF/MANIFEST.MF': b'one', 'contour/A.class': b'three' * 400}
        with tempfile.TemporaryDirectory() as scratch:
            first, second = Path(scratch) / 'first.jar', Path(scratch) / 'second.jar'
            build.archive(first, members)
            build.archive(second, dict(reversed(members.items())))
            self.assertEqual(first.read_bytes(), second.read_bytes())
            with zipfile.ZipFile(first) as jar:
                self.assertEqual(jar.namelist(), sorted(members))
                self.assertEqual({info.date_time for info in jar.infolist()}, {build.EPOCH})


class CheckTest(unittest.TestCase):
    def members(self, listed, **extra):
        return {'x.mixins.json': json.dumps({'mixins': listed}).encode(), 'contour/mixin/OneMixin.class': b'',
                'contour/mixin/OneMixin$Inner.class': b'', 'contour/mixin/deeper/Other.class': b'', **extra}

    def test_accepts_a_config_that_lists_exactly_the_package(self):
        build.check('x', RECIPE, self.members(['OneMixin']))

    def test_refuses_a_mixin_class_the_config_does_not_list(self):
        with self.assertRaisesRegex(sdk.BuildError, 'TwoMixin'):
            build.check('x', RECIPE, self.members(['OneMixin'], **{'contour/mixin/TwoMixin.class': b''}))

    def test_refuses_a_listed_mixin_with_no_class(self):
        with self.assertRaisesRegex(sdk.BuildError, 'Gone'):
            build.check('x', RECIPE, self.members(['OneMixin', 'Gone']))

    def test_refuses_a_member_of_another_artifact(self):
        with self.assertRaisesRegex(sdk.BuildError, 'belongs to another artifact'):
            build.check('x', RECIPE, self.members(['OneMixin'], **{'contour/other/Other.class': b''}))

    def test_refuses_a_class_that_refers_to_another_artifact(self):
        with self.assertRaisesRegex(sdk.BuildError, 'refers to'):
            build.check('x', RECIPE, self.members(['OneMixin'], **{'contour/Product.class': b'..contour/other/Other..'}))


class RecipeTest(unittest.TestCase):
    def test_every_catalog_target_loads_and_names_its_artifacts(self):
        catalog = sdk.load(sdk.TARGETS)
        self.assertEqual(sdk.load_target().id, catalog['default'])
        for target_id in catalog['targets']:
            with self.subTest(target=target_id):
                target = sdk.load_target(target_id)
                inputs = sdk.load(target.inputs)
                for jar in inputs['game']:
                    self.assertEqual(jar['sha256'], inputs['libraries'][jar['path']])
                self.assertEqual(list(build.recipes(target.id)), [f'contour-{target_id}'])


if __name__ == '__main__':
    unittest.main()
