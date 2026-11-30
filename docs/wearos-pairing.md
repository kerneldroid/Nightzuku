# Wear OS Wireless ADB Pairing

Steps to pair and start `shizuku_server` on Wear OS 5 and later.

## Steps

1. Enable **Developer options**: open **Settings → System → About → Software Info** and tap **Software Version** 7 times.
2. Under **Settings → Developer options**, enable **ADB debugging** and **Wireless debugging**.
3. Open **Wireless debugging → Pair new device** and keep the pairing code visible on screen.
4. Open Nightzuku, select **Pairing**, and enter the displayed pairing port and 6-digit code.
5. Return to **Wireless debugging**, note the active connection port, and select **Start** in Nightzuku.

## Troubleshooting

| Symptom | Cause | Fix |
| :--- | :--- | :--- |
| TLS / SSL handshake error | Stale ADB RSA key | **Developer options → Revoke USB debugging authorizations**, reboot, and pair again |
| Service stops in background | Battery optimization / standby | Set Nightzuku battery usage to **Unrestricted** |
| Connection timed out | Wi-Fi disconnected or wrong port | Confirm Wi-Fi is active and use the main Wireless debugging port (not the pairing port) |
