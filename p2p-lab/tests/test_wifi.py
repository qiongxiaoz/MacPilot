import subprocess
import unittest
from unittest.mock import patch

from mac.lab import shared_wifi


class WifiCandidate(unittest.TestCase):
    @patch("mac.lab.adb")
    def test_routed_wifi_needs_opt_in_and_reachable_mac(self, adb):
        mac = "192.168.10.2"
        info = b"inet 192.168.20.3/24 scope global wlan0"
        adb.return_value = info
        self.assertIsNone(shared_wifi({mac}))
        adb.side_effect = [info, subprocess.CalledProcessError(1, "ping")]
        self.assertIsNone(shared_wifi({mac}, routed=True))
        adb.side_effect = [info, b"64 bytes from 192.168.10.2: icmp_seq=1 ttl=63 time=3 ms"]
        self.assertEqual(shared_wifi({mac}, routed=True), mac)

    @patch("mac.lab.adb", return_value=b"")
    def test_cellular_cannot_open_a_wifi_listener(self, adb):
        self.assertIsNone(shared_wifi({"192.168.10.2"}, routed=True))
