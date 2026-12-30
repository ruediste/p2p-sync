# CONFLICT-02 — Concurrent Contact Field Updates

| Field        | Value                                           |
| ------------ | ----------------------------------------------- |
| **Test ID**  | CONFLICT-02                                     |
| **Feature**  | Conflict resolution / per-field contact updates |
| **Priority** | High                                            |

## Test Case Description

Verify that simultaneous updates to different fields of the same contact survive
replication, and that updates to the same field resolve deterministically.

## Prerequisites

- Common prerequisites from [README.md](README.md) are met.
- Device A and Device B are synchronized for profile `alice`.
- Alice's contact list contains `bob` with first name `Bob` and email
  `bob@old.example`.
- Connectivity between the devices can be disabled without stopping either device, see
  [Interrupting the Connection](README.md#interrupting-the-connection).

## Steps

1. Disable connectivity between Device A and Device B.

2. On Device A, edit contact `bob` and change the first name to `Robert`. Leave
   the email unchanged.

3. On Device B, edit the same contact and change the email to
   `bob@new.example`. Leave the first name unchanged.

4. Confirm that each device shows its local change while disconnected.

5. Re-enable connectivity. Both devices synchronize automatically; if necessary, click
   **Sync now** on the **Profiles** page.

6. Inspect contact `bob` on the **Contacts** page of both devices, without leaving the page in
   between.

7. Repeat the test with both devices changing the _same_ field to different values.

## Expected Result

- After the first merge, both devices show first name `Robert` and email
  `bob@new.example`; both field changes survive.
- The contact remains linked to the same profile ID and is not duplicated.
- When both devices change the same field, both devices converge to the value from
  the operation that sorts later by the contact operation order; the result is
  deterministic and identical on both devices.
- The changes appear without leaving the page.
