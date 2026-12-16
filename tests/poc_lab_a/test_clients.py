import os
from pathlib import Path
import tempfile
import unittest
from clients import allowed_url, LoginForm, private_file, require_session, Blocked


class ClientBoundaryTest(unittest.TestCase):
    def test_only_explicit_tls_lab_origins(self):
        self.assertTrue(allowed_url('https://localhost:33000/browser/login'))
        self.assertTrue(allowed_url('https://localhost:38445/realms/platform/login-actions/authenticate?code=synthetic'))
        for bad in ('http://localhost:33000/', 'https://localhost/', 'https://127.0.0.1:33000/',
                    'https://other.example:33000/', 'https://user@localhost:33000/',
                    'https://localhost:bad/', 'https://localhost:33000/#fragment', 'https://localhost:28443/'):
            with self.subTest(url=bad): self.assertFalse(allowed_url(bad))

    def test_form_action_decodes_html_without_executing_content(self):
        form=LoginForm()
        form.feed('<form id="kc-form-login" method="post" action="https://localhost:38445/realms/platform/login-actions/authenticate?a=1&amp;b=2"><input type="hidden" name="credentialId" value="fixture"></form>')
        self.assertEqual(1,form.found)
        self.assertEqual('https://localhost:38445/realms/platform/login-actions/authenticate?a=1&b=2',form.action)
        self.assertEqual({'credentialId':'fixture'},form.fields)

    def test_no_session_is_blocked_before_network(self):
        with self.assertRaises(Blocked):require_session(None)

    def test_private_file_rejects_public_mode_and_links(self):
        with tempfile.TemporaryDirectory() as name:
            path=Path(name)/'private';path.write_text('synthetic fixture only');path.chmod(0o600)
            self.assertEqual(path,private_file(path))
            path.chmod(0o644)
            with self.assertRaises(Blocked):private_file(path)
            path.chmod(0o600);link=Path(name)/'linked';link.symlink_to(path)
            with self.assertRaises(Blocked):private_file(link)
            hard=Path(name)/'hard';os.link(path,hard)
            with self.assertRaises(Blocked):private_file(path)


if __name__=='__main__':unittest.main(verbosity=2)
