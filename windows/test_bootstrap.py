import os
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main
from unittest.mock import patch

import bootstrap
from dotenv import dotenv_values


class SetupTests(TestCase):
    def test_create_and_repair(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, {}, clear=True):
            config = Path(tmp) / ".env"
            sample = Path(__file__).resolve().parents[1] / "worker" / ".env.example"
            (config.parent / ".env.example").write_bytes(sample.read_bytes())
            with patch.object(bootstrap, "CONFIG", config), patch.object(bootstrap, "ROOT", config.parent):
                bootstrap.configure()
                settings = dotenv_values(config)
                self.assertEqual(settings["DEVICE"], "auto")
                self.assertRegex(settings["API_TOKEN"], r"^[a-zA-Z0-9_-]{32}$")
                os.environ["RSV_NEW_TOKEN"] = "hf_test"
                bootstrap.configure()
                del os.environ["RSV_NEW_TOKEN"]
                bootstrap.configure()
                saved = dotenv_values(config)
                self.assertEqual(saved["API_TOKEN"], settings["API_TOKEN"])
                self.assertEqual(saved["HF_TOKEN"], "hf_test")

    def test_bind_address(self):
        for address in ["0.0.0.0", "127.0.0.1", "192.168.0.1", "100.128.1.1", "100.63.1.1"]:
            with self.assertRaises(ValueError):
                bootstrap.serve(address)
        with patch("uvicorn.run") as server, patch.object(bootstrap, "load_dotenv"):
            with patch.dict(os.environ, {"API_TOKEN": "test"}):
                bootstrap.serve("100.80.1.2")
                server.assert_called_once_with("main:app", host="100.80.1.2", port=8000, workers=1)


if __name__ == "__main__":
    main()
