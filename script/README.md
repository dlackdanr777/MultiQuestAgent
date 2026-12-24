## Read-only APK update check

Run `python check_apk_update.py existing.apk candidate.apk` with Python 3.11+,
Java and Android SDK build-tools (`ANDROID_HOME` or `ANDROID_SDK_ROOT`).
Exit 0 requires matching packages and signer sets, increasing versionCode,
both v2 signatures and a candidate ARM64 libadb.so. Exit 1 means a failed
check or invalid input; 2 indicates missing tools or invalid arguments.
This does not install, sign or guarantee compatibility with a device.

## mDNS discovery

In order to avoid manually typing the randomly generated port each time, this is an mDNS discovery script for the service types used on the Meta Quest headsets for ADB: `_adb_secure_connect._tcp.local` (Android 10) and `_adb-tls-connect._tcp.local` (Android 12).
This is done in order to automatically discover the IP and port of the spawned ADB TLS server and establish the connection.

```
$ pip3 install -r requirements.txt
[...]

$ python3 discover-and-connect.py
Waiting for a device, press Enter to abort...
Found: 192.168.1.100:73313
connected to 192.168.1.100:73313
```