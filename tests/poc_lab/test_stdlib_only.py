from pathlib import Path
import tempfile
import unittest
from stdlib_only import audit


class ControllerDependencyTest(unittest.TestCase):
    def test_actual_controller_and_transitive_local_modules(self):
        modules=audit(Path(__file__).parent)
        self.assertTrue({'guard','runtime','readiness','oracle'}<=set(modules))

    def test_nonstdlib_import_is_rejected_without_importing_it(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'entry.py').write_text('import requests\n')
            with self.assertRaises(ValueError):audit(root,('entry',))

    def test_transitive_local_dependency_is_checked(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'entry.py').write_text('from local_helper import value\n')
            (root/'local_helper.py').write_text('import third_party_package\n')
            with self.assertRaises(ValueError):audit(root,('entry',))

    def test_dynamic_imports_do_not_evade_the_check(self):
        for source in ('__import__("third_party")\n','import importlib\nimportlib.import_module("third_party")\n'):
            with tempfile.TemporaryDirectory() as directory:
                root=Path(directory);(root/'entry.py').write_text(source)
                with self.assertRaises(ValueError):audit(root,('entry',))

    def test_singly_local_standard_library_positive(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'entry.py').write_text('import ssl, json\nfrom pathlib import Path\n')
            self.assertEqual(['entry'],audit(root,('entry',)))

    def test_symlinked_dependency_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'entry.py').write_text('import local_helper\n')
            (root/'target.py').write_text('import json\n')
            (root/'local_helper.py').symlink_to(root/'target.py')
            with self.assertRaises(ValueError):audit(root,('entry',))


if __name__=='__main__':unittest.main(verbosity=2)
