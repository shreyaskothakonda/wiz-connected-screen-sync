# Local bulb seed (debug builds only)

Put `bulbs.json` here to have a debug build add Tuya/Wipro bulbs with their local keys on launch, so the keys
don't have to be typed with the remote. The file is git-ignored; never commit it (the repo is public).

```json
[
  {"name": "Living Room", "ip": "192.168.1.7", "devId": "<device id>", "key": "<local key>", "version": "3.5"}
]
```

Then `./gradlew installDebug`. A key already entered on the TV is kept. The IP is refreshed by Find bulbs.
