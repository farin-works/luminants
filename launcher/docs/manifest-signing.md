# Manifest trust and release signing

The remote JSON manifest is the root of trust for the managed game files. Production builds accept only a valid HTTPS manifest at the exact `LUMINANTS_DATA` URL. As currently implemented in `src-tauri/src/manifest.rs`, the launcher expects the detached **Ed25519 signature of the raw HTTP response bytes**, hex encoded, in the HTTP response header `X-Luminants-Signature`.

Verification keys must be built into the native application by a trusted release pipeline, never obtained from the same manifest being verified. The preferred compile-time variable is `LUMINANTS_MANIFEST_PUBLIC_KEYS`, a comma-separated list of `<key-id>=<64-hex-public-key>` pairs. A legacy single key in `LUMINANTS_MANIFEST_PUBLIC_KEY` is accepted as key ID `default` for older deployments. No keys are automatically generated or embedded by the project.

Every production manifest includes a **strictly positive `revisionNumber`**, separate from its human-readable `revision`. The client stores the maximum accepted revision number and raw SHA-256 fingerprint under the user's native app configuration directory, then refuses a lower number or different manifest bytes for the same number. Deleting or altering local application data can invalidate this floor: preventing rollback by an attacker with full local filesystem control requires an additional trusted OS/server monotonic counter and is **not yet guaranteed**.

## One-time key preparation

The following OpenSSL example is for authorized release maintainers. Keep `private.pem` in secure offline or CI secrets storage; never add it to source control.

```sh
openssl genpkey -algorithm Ed25519 -out private.pem
openssl pkey -in private.pem -pubout -out public.pem
openssl pkey -in private.pem -pubout -outform DER | tail -c 32 | xxd -p -c 64
```

The final command prints a 64-character hexadecimal public key. Select a stable lowercase key ID such as `release-2026a` and configure the public key at **compile time**. Ensure `LUMINANTS_ASSET_HOSTS` includes your real, audited HTTPS background/resource-pack CDN host names. The seven Modrinth JARs are separately allowed only from `cdn.modrinth.com` by default. Never list a wildcard or copy a placeholder host from the following schematic command into a release.

```sh
LUMINANTS_MANIFEST_PUBLIC_KEYS='release-2026a=<64-hex-public-key>' \
LUMINANTS_ASSET_HOSTS='assets.your-actual-approved-domain.example' \
pnpm tauri build
```

## Sign a publication

After finalizing the JSON and all hashes, use the exact bytes that your server will return:

```sh
openssl pkeyutl -sign -rawin -inkey private.pem -in manifest.json -out manifest.sig
xxd -p -c 128 manifest.sig
```

Configure the HTTPS endpoint to return the **exact** `manifest.json` bytes with `X-Luminants-Signature: <128-hex-signature>` and `X-Luminants-Key-Id: release-2026a`. Normalizing line endings, re-serializing JSON, or changing whitespace after signing invalidates the signature. The response must not redirect. For the legacy single-key build only, omission of `X-Luminants-Key-Id` selects the key named `default`.

The manifest must contain an immutable positive `revisionNumber`, genuine downloads with immutable hashes, `schemaVersion: 1`, a compatible `minLauncherVersion`, and the exact seven-mod allowlist. Increase `revisionNumber` every time **any** signed byte changes, including background URLs or whitespace; never reuse numbers. `mock/manifest.json` is **not** a production manifest: it contains an unsigned loopback background URL and a development-only revision.

## Rotation without a key delivery loophole

1. While the old key is trusted, ship an application release containing **both** old and new public keys in `LUMINANTS_MANIFEST_PUBLIC_KEYS`. The signer still uses the old key ID initially.
2. Publish a newly signed manifest with an increased `revisionNumber`, switch the HTTP `X-Luminants-Key-Id` header to the new key, and confirm upgraded clients accept it. Older clients will reject it, so ensure `minLauncherVersion` and the rollout policy account for that.
3. Once clients have upgraded, remove the old public key in a subsequent app release. This is a new compiled trust root; manifests alone never install, rotate or revoke keys.
4. If the previous signing key is compromised, perform an out-of-band **trusted launcher update**. Simply accepting a key proposed by a remote manifest would be insecure.

## Deployment checklist

Release engineering must provide genuine keys from protected signing infrastructure, a real CDN allowlist, backed-up build records containing the last published `revisionNumber`, signature verification tests, and independent signed Windows/Linux installers. The local revision floor prevents normal server-side rollback for a given user profile, but is not tamper-proof against users or malware with write access to their app data. Key rollover requires a launcher release and staged deployment. Independent OS package signing and the secure app updater are separate release gates.
