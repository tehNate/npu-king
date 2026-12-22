# NPU King release signing (0.6.0+)

Release APKs are signed with the NPU King release keystore. The keystore and
`keystore.properties` are **never committed** (both are gitignored) and live on
the build host at:

- `/root/keys/npu-king/release.jks` (mode 600)
- `/root/npu-king/keystore.properties` (mode 600; referenced by Gradle)
- encrypted backup copy: `/root/backups/npu-king-release-20261222/`

Certificate SHA-256: `52:55:35:77:12:C3:65:76:77:C0:1B:F7:D9:D5:9F:A1:61:C3:1E:BE:4C:9C:21:D7:8E:20:FB:9C:4E:B5:44:7A`

Build:

```bash
cd /root/npu-king
./gradlew test assembleRelease
# output: app/build/outputs/apk/release/app-release.apk
```

Verify the signer and version:

```bash
/opt/android-sdk/build-tools/35.0.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
/opt/android-sdk/build-tools/35.0.0/aapt dump badging app/build/outputs/apk/release/app-release.apk | head -1
```

The 0.6.0 release APK is `NPU-King-0.6.0-release.apk`
(SHA-256 `62f74847779644f69851c43cab54e88628519a9d8d5f3f57fde081d47e53821a`).
It defaults to `https://batch.coco.cc` with a network-level fallback to
`https://batch.cocoio.cc` while the new hostname's DNS/TLS is being cut over.
The default company pool is `batchdaddy-mainnet` (mainnet BATCH #1011).
