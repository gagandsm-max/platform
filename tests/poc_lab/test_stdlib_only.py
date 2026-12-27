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

    def test_actual_two_directory_host_runner_graph(self):
        root=Path(__file__).parent
        modules=audit(root,('run_a','host_controller','runtime','guard','readiness'),(root.parent/'poc_lab_a',))
        self.assertTrue({'run_a','host_controller','clients','guard','runtime','packet'}<=set(modules))

    def test_duplicate_local_module_across_roots_is_ambiguous(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);one=root/'one';two=root/'two';one.mkdir();two.mkdir()
            (one/'entry.py').write_text('import shared\n')
            (one/'shared.py').write_text('import json\n')
            (two/'shared.py').write_text('import json\n')
            with self.assertRaises(ValueError):audit(one,('entry',),(two,))


if __name__=='__main__':unittest.main(verbosity=2)
