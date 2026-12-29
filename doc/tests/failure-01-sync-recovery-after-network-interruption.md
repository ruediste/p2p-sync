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
- Node A and Node B are synchronized for user `alice`.
- The connection can be interrupted without stopping either node, see
  [Interrupting the Connection](README.md#interrupting-the-connection).
- A file large enough that its transfer takes at least ten seconds, for example 60 MiB with a
  bandwidth of 30 Mbit/s.

## Steps

1. On Node A, write a message to **Myself** and attach the file, but do not send it. The draft
   is transferred to Node B.

2. On Node B, open the **Users** page and wait until it shows that several MiB have been
   received.

3. Interrupt the connection for five seconds. Wait until more data has been received.

4. Interrupt the connection again, until the **Users** page of Node B does not show the
   transfer anymore. This takes about 30 seconds.

5. Restore the connection. Click **Sync now** on Node B, or wait.

6. When the transfer is complete, open the draft on Node B and send it.

7. Save the attachment of the sent message on Node B and compare the checksums.

## Expected Result

- After the short interruption, the same transfer continues.
- After the long interruption, the **Users** page of Node B shows no transfer until the nodes are
  connected again. The next transfer only contains the remaining data: the amount received
  in both transfers together is about the size of the file.
- The draft on Node B never shows an incomplete attachment.
- The checksums are equal.
- Node A shows the message among the sent messages, and the draft is gone on both nodes.
