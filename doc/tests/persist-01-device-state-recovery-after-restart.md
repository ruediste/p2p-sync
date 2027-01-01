# PERSIST-01 — Device State Recovery after Restart

| Field        | Value            |
| ------------ | ---------------- |
| **Test ID**  | PERSIST-01       |
| **Feature**  | Data persistence |
| **Priority** | High             |

## Test Case Description

Verify that configured profiles, the `PeerId` of the device, and file contents are
restored from `device.db` after a clean restart.

## Prerequisites

- Common prerequisites from [README.md](README.md) are met.
- Device A is running with profile `alice`.
- A folder `Documents` has been created and mounted, see the
  [two-device setup](README.md#two-device-setup). `$FA/persist.txt` exists with content
  `Persistence Test`.
- The `PeerId` of the device is recorded from the startup output or `/state`.

## Steps

1. Confirm the baseline state on Device A:

   ```bash
   curl -s http://127.0.0.1:9222/state
   cat $FA/persist.txt
   ```

2. Stop Device A cleanly by closing the application window or terminating the
   process normally and waiting for shutdown to finish.

3. Start Device A again with the same `device.db` path and the same `--drive` port.

4. Inspect the profile list and file content:

   ```bash
   curl -s http://127.0.0.1:9222/state
   cat $FA/persist.txt
   ```

## Expected Result

- Profile `alice` is still configured on Device A.
- The `PeerId` of the device is unchanged.
- The folders are mounted again, and `persist.txt` contains `Persistence Test`.
- No corruption error, missing-profile error, or storage-open error is reported.
- A subsequent `StorageCheckMain` run would report a structurally valid file
  (covered separately by PERSIST-02).
