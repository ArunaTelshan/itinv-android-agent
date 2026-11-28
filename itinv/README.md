# IT Inventory Android agent (fork of MDMesh)

This fork builds the Android Device Owner agent used by the IT Inventory system. The server side is IT Inventory's
own PHP server, which implements the MDMesh agent protocol (`proto/`). Upstream: https://github.com/MDMesh-app/MDMesh
(Apache-2.0). Upstream's NOTICE, file headers and licences are kept; modified files say so.

Changes from upstream:
- Package id `com.itinventory.agent`, app name "IT Inventory Agent", texts without the MDMesh name.
- The server address keeps its path (`https://host/inventory`), for servers that live under a folder.
- Enrolment over USB (ADB): `AdbEnrollReceiver`, only callable from the ADB shell, before enrolment.
- Android TV boxes: leanback launcher entry and banner.
- CI: `.github/workflows/itinv-agent.yml` (upstream's workflows are removed). A tag `agent-vX.Y.Z` builds, signs and
  publishes the APK and `android-agent.json`.

Signing: the release key's checksum is in `itinv/agent-signature-checksum`. Every enrolled device trusts only APKs
signed with that key; losing it means factory-resetting every device.
