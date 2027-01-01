import unittest
from unittest.mock import patch
from launch import bind_address, main


class LaunchTests(unittest.TestCase):
    def test_private_bind_only(self):
        for good in ("127.0.0.1", "100.64.0.1", "100.127.255.254"):
            self.assertEqual(bind_address(good), good)
        for bad in ("0.0.0.0", "::", "192.168.0.1", "100.63.0.1", "100.128.0.1", "example.org"):
            with self.assertRaises(ValueError):
                bind_address(bad)

    @patch("launch.uvicorn.run")
    @patch("launch.load_dotenv")
    def test_token_required(self, _dotenv, launch):
        with patch.dict("os.environ", {"API_TOKEN": ""}, clear=True):
            with self.assertRaises(ValueError):
                main()
        launch.assert_not_called()
        with patch.dict("os.environ", {"API_TOKEN": "test", "GHOSTLINE_BIND": "100.80.1.2"}, clear=True):
            main()
        launch.assert_called_once_with("main:app", host="100.80.1.2", port=8000, workers=1)
