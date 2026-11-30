# Releases and Verification

All official Nightzuku releases are built, signed, and attested automatically in GitHub Actions CI (`.github/workflows/release.yml`), never locally.

Each tagged release publishes:
- Standard APK (`kerneldroid.nightzuku`)
- Alternate application ID APK
- Compatibility-stub APK
- Build provenance bundle (`nightzuku-provenance.sigstore.json`)

**Immutable releases are enabled** on this repository: once a release is published, its Git tag and attached assets cannot be edited or replaced. Any follow-up fix ships under a new version tag.

## Verify a downloaded APK

Install the GitHub CLI (`gh`) and sign in (`gh auth login`), then verify the APK against GitHub build provenance:

```sh
gh attestation verify ./nightzuku-vX.Y.Z-release.apk \
  --repo kerneldroid/Nightzuku \
  --signer-workflow kerneldroid/Nightzuku/.github/workflows/release.yml
```

To verify offline using the provenance bundle from the release page, add `--bundle ./nightzuku-provenance.sigstore.json`.

You can also verify the immutable release and its asset directly:

```sh
gh release verify vX.Y.Z --repo kerneldroid/Nightzuku
gh release verify-asset vX.Y.Z ./nightzuku-vX.Y.Z-release.apk --repo kerneldroid/Nightzuku
```
