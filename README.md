# SSH Deck Android v0.4.0

A dark, monospace Android SSH control deck for a Raspberry Pi, with Gemini-assisted Bash generation, a bounded agent loop, GitHub-hosted Markdown skills, remote file editing, and a foreground connection service.

## Build
The GitHub Actions workflow builds a debug APK on pushes to `main` and on manual dispatch. It uploads `app-debug.apk` as `ssh-deck-debug-apk`.

## First launch
1. Open **Settings** and enter the Raspberry Pi host, SSH port, username, and password.
2. Enter a Gemini API key and choose a model (the default is `gemini-2.5-flash`).
3. Optionally configure a GitHub PAT, owner, repository, and skills folder.
4. Return to **Terminal**, tap **CONNECT**, then use the terminal and AI tools.

## Security notes
- SSH host-key verification is currently permissive to avoid first-run host-key enrollment friction on a private LAN. This is vulnerable to man-in-the-middle attacks. For use beyond a trusted isolated LAN, replace the permissive verifier with pinned/known-host verification.
- Remote shell commands execute with the configured SSH account's privileges. Review AI-generated commands before running them. The AI Command flow shows a confirmation dialog; the agent loop runs its bounded steps after explicit user start.
- The remote file delete action is destructive. It is separately confirmed in the UI.
- Secrets are encrypted using an Android Keystore AES-GCM key and stored in private app preferences. Android backup is disabled.
- GitHub skill files are read as Markdown and included only when their names/content overlap with words in the request.

## Implementation notes
- Remote file operations use base64 and shell commands, so no SFTP subsystem is required on the Pi.
- The heartbeat uses a no-op shell probe, avoiding dependence on SSHJ keep-alive API overloads.
- The app uses password authentication. SSH key import and host-key pinning are not included in this release.
