# FAILURE-01 — Sync Recovery after Network Interruption

| Field        | Value                                           |
| ------------ | ----------------------------------------------- |
| **Test ID**  | FAILURE-01                                      |
| **Feature**  | Synchronization robustness / resumable transfer |
| **Priority** | High                                            |

## Test Case Description

Verify that an interrupted transfer of a large attachment continues when connectivity returns,
instead of starting again, and that the content is correct at the end.

## Prerequisites

- Common prerequisites from [README.md](README.md) are met.
- Device A and Device B are synchronized for profile `alice`.
- The connection can be interrupted without stopping either device, see
  [Interrupting the Connection](README.md#interrupting-the-connection).
- A file large enough that its transfer takes at least ten seconds, for example 60 MiB with a
  bandwidth of 30 Mbit/s.

## Steps

1. On Device A, write a message to **Myself** and attach the file, but do not send it. The draft
   is transferred to Device B.

2. On Device B, open the **Profiles** page and wait until it shows that several MiB have been
   received.

3. Interrupt the connection for five seconds. Wait until more data has been received.

4. Interrupt the connection again, until the **Profiles** page of Device B does not show the
   transfer anymore. This takes about 30 seconds.

5. Restore the connection. Click **Sync now** on Device B, or wait.

6. When the transfer is complete, open the draft on Device B and send it.

7. Save the attachment of the sent message on Device B and compare the checksums.

## Expected Result

- After the short interruption, the same transfer continues.
- After the long interruption, the **Profiles** page of Device B shows no transfer until the devices are
  connected again. The next transfer only contains the remaining data: the amount received
  in both transfers together is about the size of the file.
- The draft on Device B never shows an incomplete attachment.
- The checksums are equal.
- Device A shows the message among the sent messages, and the draft is gone on both devices.
