# V19 signing and recovery

The published V19 build 36 APK uses the certificate SHA-256
`8004f2c9f513ab88a23a4e4801a4afe02111bcf4dee6a97a089c35022fde2210`.
Its matching private-key entry was found in the debug keystore of the Codespace
used to build it. A certificate fingerprint alone is not a private key.
The key expires in November 2056. V18 uses a different signing identity.

**The local Codespace is not a permanent backup.** Complete the steps below
before deleting or rebuilding it. The original key is an Android debug key:
its default passwords are publicly known, so protect the file itself carefully.
Never commit it, paste it into an issue, or upload it unencrypted.
Only trusted repository administrators and trusted workflows should have access
to the signing secrets. Anyone who obtains the private key can sign updates.

## Set up the secrets from an Android phone

The workflows in `.github/workflows` must first be committed and pushed to
`main`. They are manual workflows and do not publish a release.
Sign in to GitHub with an account that can administer this repository. In a
mobile browser, open the repository, then **Settings → Secrets and variables →
Actions → Secrets → New repository secret**. Add these secrets individually:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 of the original keystore, not a certificate. See the safe transfer below. |
| `ANDROID_KEYSTORE_PASSWORD` | The keystore password. |
| `ANDROID_KEY_ALIAS` | The alias of its private-key entry. |
| `ANDROID_KEY_PASSWORD` | The private-key password. |
| `ANDROID_BACKUP_PASSPHRASE` | A new, unique, randomly generated passphrase of at least 20 characters, used only to encrypt the backup. |

Save the alias, both keystore passwords and backup passphrase separately in a
password manager, and keep an additional offline recovery copy. Do not put
them inside the encrypted backup or alongside its downloaded file. The
original keystore was created using Android's default debug signing
configuration; the alias and defaults are described in the
[Android build tools source](https://android.googlesource.com/platform/tools/build/+/refs/heads/marshmallow-dr-release/builder/src/main/java/com/android/builder/signing/DefaultSigningConfig.java).
The debug key and store use the default password. Avoid posting those values
or the keystore in public.

For `ANDROID_KEYSTORE_BASE64`, avoid displaying or copying the private key
into the browser. On your phone, open the **same existing Codespace** in the
browser and open its terminal. Authenticate GitHub CLI as a repository
administrator with `gh auth login --hostname github.com --web`, following
its sign-in prompts. The account must have permission to manage Actions
secrets. Then run this command; it transfers the key directly to the secret
without printing it:

```sh
base64 -w 0 "$HOME/.android/debug.keystore" | gh secret set ANDROID_KEYSTORE_BASE64 --repo Kvngz3n0/ImperialreaderApp
```

Do not run it in a different or newly created Codespace: a different debug
keystore can have the same filename. If the original Codespace or key is
unavailable, stop rather than creating a replacement. Ask an administrator to
help if secret management is denied. GitHub does not allow reading a stored
secret back through its settings page.

## Download and keep the encrypted backup

After adding the secrets and pushing the workflows, open **Actions → Back up
Imperial Reader signing key → Run workflow**, select `main`, and run it. Open
the successful run and download **ImperialReader-encrypted-signing-key** under
Artifacts. Extract the downloaded ZIP to obtain `ImperialReader-signing-key.gpg`.
The workflow checks that the keystore contains a private-key entry with the
V19 fingerprint, encrypts it with GnuPG AES-256 and verifies decryption.
Only the encrypted file is uploaded.

The Actions artifact is temporary: it is configured for seven days and can
also disappear when the run or repository is deleted. Download it promptly
and keep multiple encrypted copies in independent long-term storage, including
an offline copy. Store the passphrase separately in a password manager and
offline recovery copy. Test recovery before relying on the backup. Losing the
passphrase makes the backup unusable; losing both the key and backup prevents
signing compatible updates.

## Restore on Android

In a trusted terminal such as Termux, install GnuPG, extract the Actions
artifact ZIP, then run the following in a private folder. GnuPG prompts for
the backup passphrase; do not put it in a command or log.

```sh
gpg --pinentry-mode loopback --output ImperialReader-restored.keystore --decrypt ImperialReader-signing-key.gpg
```

Use a JDK's `keytool -list -v -keystore ImperialReader-restored.keystore` to
check for a `PrivateKeyEntry` and the V19 SHA-256 fingerprint above. It prompts
for the saved keystore password. To restore the GitHub secret, transfer this
verified file directly with `base64 -w 0 ImperialReader-restored.keystore |
gh secret set ANDROID_KEYSTORE_BASE64 --repo Kvngz3n0/ImperialreaderApp` from
a trusted terminal authenticated as a repository administrator. Restore the
other secrets separately from the password manager. Securely remove the
decrypted copy when no longer needed.

## Build a signed APK

Open **Actions → Build signed Imperial Reader release → Run workflow**, select
`main`, and run it. The job fails if secrets are absent, signs the release APK
without putting the keystore inside it, verifies that its sole signer has the
V19 fingerprint, and uploads the APK as a seven-day Actions artifact. It does
not publish the APK. The temporary keystore is removed by the signing step.
Use only reviewed, trusted workflow code and protect the main branch: code
allowed to run with these secrets could steal them.

An APK update also requires the same application ID, a higher version code,
and compatible app data. Verify the APK on a device before publishing it.
V18 installations cannot be updated in place with this different V19 key.
The existing debug-build workflow uses a runner-generated debug key; its APK
is not a compatible replacement for this signed release.
