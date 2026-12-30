# STORAGE-02 — Concurrent File Access and Synchronization

| Field        | Value                          |
| ------------ | ------------------------------ |
| **Test ID**  | STORAGE-02                     |
| **Feature**  | Storage / device state locking |
| **Priority** | High                           |

## Test Case Description

Verify that using files while synchronizing neither blocks nor fails.

## Prerequisites

- The [two-device setup](README.md#two-device-setup) including the folder has been performed.

## Steps

1. Copy enough data into the folder on Device A that the transfer takes several seconds, both a
   large file and many small ones:

   ```bash
   head -c 300M /dev/urandom > $FA/large.bin
   mkdir $FA/small; for i in $(seq 300); do echo $i > $FA/small/$i; done
   ```

2. Meanwhile, use files on Device B for at least 10 seconds:

   ```bash
   mkdir $FB/work
   for i in $(seq 200); do
     timeout 10 sh -c "echo $i > $FB/work/f && cat $FB/work/f && mv $FB/work/f $FB/work/g && rm $FB/work/g" \
       || echo FAILED
   done | grep -c -v FAILED
   ```

3. Wait for the synchronization to finish and compare the folders with `diff -r $FA $FB`.

4. Stop both devices and [check the storage](persist-02-storage-consistency-check.md).

## Expected Result

- The loop prints 200. No operation fails or takes longer than 10 seconds.
- There are no differences between the folders.
- The storage check reports no errors.
