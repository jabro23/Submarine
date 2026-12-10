import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import weather_mirror as mirror


class WeatherMirrorTests(unittest.TestCase):
    def test_idle_service_does_not_call_open_meteo_or_upload(self):
        with tempfile.TemporaryDirectory() as work, patch.object(mirror, "disk", return_value={"_embedded": {"items": []}}), \
                patch.object(mirror, "upload") as upload, patch.object(mirror, "forecast") as forecast:
            self.assertTrue(mirror.sync("fake", [{"id": 472045}], Path(work)))
            upload.assert_not_called()
            forecast.assert_not_called()

    def test_two_requests_for_same_city_publish_once(self):
        names = ["472045-1765548000000.req", "472045-1765548002000.req"]
        items = [{"name": name, "type": "dir"} for name in names]
        city = {"id": 472045, "name": "Воронеж"}
        with tempfile.TemporaryDirectory() as work, patch.object(mirror, "disk", return_value={"_embedded": {"items": items}}) as disk, \
                patch.object(mirror, "upload") as upload, patch.object(mirror, "forecast", return_value={"hourly": {}}) as forecast, \
                patch.object(mirror, "month_for", return_value={}), patch.object(mirror.time, "time", return_value=1765548003):
            folder = Path(work)
            self.assertTrue(mirror.sync("fake", [city], folder))
            self.assertTrue(mirror.sync("fake", [city], folder))
            upload.assert_called_once()
            forecast.assert_called_once_with(city)
            self.assertEqual("472045.json", upload.call_args.args[1])
            self.assertEqual(1765548002000, json.loads((folder / "served.json").read_text())["472045.json"])
            self.assertTrue(any(call.args[-1] == "DELETE" for call in disk.call_args_list))
