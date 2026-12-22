# Backups

This public repository intentionally keeps no binary or private backups.

The working backups from development contain real device configuration, tokens, signing material and machine-specific paths, so they live outside Git and are never uploaded. Keeping them here would be worse than losing a little history: a leaked phone token or signing key cannot be un-leaked by deleting a later commit.

What is kept in public instead:

- Git history and tags for source-level rollback.
- `dist/NekoLink-1.0.8.apk` plus GitHub Releases for the shipped build.
- The scrubbed engineering reports under `reviews/` for the reasoning and test record behind the release.

Before building a release yourself, copy `data/devices.example.json` to `data/devices.json` (ignored by Git) and use your own keystore via environment variables; never place a keystore, password, or real device token in this folder.
