"""Hardware test. Explicit opt-in requires the lab APK and a USB phone."""
import os
import subprocess
import sys
import unittest


@unittest.skipUnless(os.getenv('P2P_DEVICE') == '1', 'USB device test on shared Wi-Fi')
class OnDevice(unittest.TestCase):
    def test_wireless_delivery_after_usb_signaling_closes(self):
        cmd = [sys.executable, "-m", "mac.lab", "--seconds", "2", "--mbps", "1", "--stun", ""]
        if interface := os.getenv('P2P_ROUTED_WIFI_INTERFACE'):
            cmd.extend(["--interface", interface, "--routed-wifi"])
        p = subprocess.run(cmd, timeout=75, capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stdout)
        self.assertIn("USB signaling closed", p.stdout)
        self.assertIn("DELIVERED", p.stdout)
