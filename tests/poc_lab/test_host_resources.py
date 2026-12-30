"""Simulator HOST-RESOURCES-MIB rows used for processor and memory percentages."""
import unittest

from oracle import records


class HostResourcesSimulatorTest(unittest.TestCase):
    def test_devices_with_cpu_memory_publish_host_resources(self):
        for device_id in ("D01", "D02"):
            text = records(device_id)
            self.assertIn("1.3.6.1.2.1.25.3.3.1.2.1|2|20", text)
            self.assertIn("1.3.6.1.2.1.25.2.3.1.2.1|6|1.3.6.1.2.1.25.2.1.2", text)
            self.assertIn("1.3.6.1.2.1.25.2.3.1.5.1|2|1048576", text)
            self.assertIn("1.3.6.1.2.1.25.2.3.1.6.1|2|524288", text)

    def test_devices_without_cpu_memory_omit_host_resources(self):
        for device_id in ("D03", "D04", "D05", "D06", "D07", "D08", "D09"):
            text = records(device_id)
            self.assertNotIn("1.3.6.1.2.1.25.", text)


if __name__ == "__main__":
    unittest.main()
