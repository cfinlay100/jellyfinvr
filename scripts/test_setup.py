import io
import json
import unittest
from unittest.mock import patch

import setup


class SetupTest(unittest.TestCase):
    @patch("setup.subprocess.run")
    @patch("setup.getpass.getpass", return_value="test-password")
    @patch("setup.http.client.HTTPSConnection")
    def test_authentication_keeps_secrets_out_of_command(self, connect, prompt, run):
        connection = connect.return_value
        response = io.BytesIO(b'{"AccessToken":"test-token"}')
        response.status = 200
        connection.getresponse.return_value = response
        data = setup.session("https://example.org/jellyfin/", "viewer", "a"*32, "b"*32)
        method, path, body, _ = connection.request.call_args.args
        self.assertEqual((method, path), ("POST", "/jellyfin/Users/AuthenticateByName"))
        self.assertEqual(json.loads(body)["Pw"], "test-password")
        setup.upload("session", data)
        self.assertNotIn("test-token", str(run.call_args.args))
        self.assertNotIn(b"test-password", run.call_args.kwargs["input"])
        self.assertEqual(data.splitlines()[-1], b"test-token")

    @patch("setup.getpass.getpass")
    def test_bad_inputs_rejected_before_prompt(self, prompt):
        for address in ("http://host", "https://user@host", "https://host/?secret"):
            with self.assertRaises(ValueError):
                setup.session(address, "viewer", "a"*32, "b"*32)
        prompt.assert_not_called()
        with self.assertRaises(ValueError):
            setup.upload("../session", b"")
