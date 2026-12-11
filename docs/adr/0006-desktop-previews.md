# ADR-0006: Windows and Mac release previews

Status: accepted by the owner’s Windows/Mac implementation and joint release request, 2026-12-11.

Add native Windows x64 and macOS Apple silicon/Intel behind the existing Tauri adapters. Preserve explicit pairing approval, certificate identity, feature permissions and sanitized diagnostics. Embed optional Tailscale connectivity; the separate client is not a prerequisite. Linux-only Slumber and calling integrations remain platform-specific.

Build and exercise packages on hosted OS runners from the release commit. Keep Android and Linux signing identities. Without production Windows and Apple credentials, publish clearly labelled previews: unsigned Windows portable ZIP/MSIX and ad hoc signed, unnotarized Mac DMGs. Authenticate their bytes in the signed release inventory without implying OS publisher trust. Windows and Mac use manual downloads; they must never install the Linux update payload.

Package tests establish only the boundaries they exercise. Record remaining device checks and signing limits in each release’s notes. Existing exclusions for remote input, arbitrary commands, media controls, a full SMS client and iOS remain.
