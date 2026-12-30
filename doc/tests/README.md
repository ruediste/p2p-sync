# Manual Test Cases

This directory contains manual test cases for p2p-sync. Each test case is a
separate Markdown file and uses the same fields: **Test ID**, **Feature**,
**Test Case Description**, **Prerequisites**, **Steps**, and **Expected Result**.
Notes are added only where the implementation detail matters for
interpreting a result.

## Common Prerequisites

- Run Maven commands in these test cases from the repository root.
- The project builds with `mvn compile` and runs with Java 25.
- Two application instances are available, referred to below as **Device A** and
  **Device B**. Each instance must own its own `device.db` file; never open the same
  database file from two processes.
- The examples use SwingDrive on `http://127.0.0.1:9222` for Device A and
  `http://127.0.0.1:9223` for Device B, see [Swing Drive](../swingdrive.md).
- The devices find each other using mDNS, so they have to be on the same local network. There is
  no way to enter the address of a device. mDNS is only used on physical network interfaces.
- Neither the device storage nor exported access keys are encrypted. Use disposable test profiles
  and test data.

## General Instructions for Scripted Execution

- Take one screenshot of each screen encountered
- Avoid repeatedly taking screenshots of the same screen, when no significant changes are present
- If a screen shows new data (such a an empty table now containing rows), take a separate screenshot of the changed state
- Write findings into `TODO.md`
- After updating `TODO.md`, inspect the screenshots and report findings in `TODO.md` as well

## Two-Device Setup

Most synchronization tests need two devices hosting the same profile. The setup can be done in the
UI, or scripted using SwingDrive as shown here.

1. Compile once and create a new directory for the databases:

   ```bash
   mvn -q compile
   T=$(mktemp -d)
   ```

2. Start Device A on SwingDrive port 9222, and Device B in another terminal with `device-b.db` and
   port 9223:

   ```bash
   mvn -q test-compile exec:java \
     -Dexec.args="--drive 9222 $T/device-a.db"
   ```

3. Create the profile on Device A, and export its access key on the **Profiles** page:

   ```bash
   A=http://127.0.0.1:9222; B=http://127.0.0.1:9223
   curl -s $A/ui/type -d '{"selector":{"name":"setup-newProfileName"},"value":"alice"}'
   curl -s $A/ui/click -d '{"selector":{"name":"setup-createProfile"}}'
   curl -s $A/ui/click -d '{"selector":{"name":"nav-profiles"}}'
   curl -s $A/ui/click -d '{"selector":{"name":"exportAccessKey-0"}}'
   curl -s $A/ui/choose-file -d "{\"path\":\"$T/alice.p2pkey\"}"
   ```

4. Import the access key on Device B:

   ```bash
   curl -s $B/ui/click -d '{"selector":{"name":"setup-importAccessKey"}}'
   curl -s $B/ui/choose-file -d "{\"path\":\"$T/alice.p2pkey\"}"
   curl -s $B/ui/click -d '{"selector":{"name":"nav-profiles"}}'
   ```

5. Wait until Device B has downloaded the data of the profile. The **Profiles** page then shows that one
   other device has been found, and when it was last synchronized:

   ```bash
   curl -s $B/ui/wait -d '{"selector":{"name":"profileSyncStatus-0"},"containsText":"Last synchronized","timeoutMillis":30000}'
   ```

6. For tests with files, create a folder on Device A and mount the folders on both devices. This
   requires Linux with `libfuse3`:

   ```bash
   curl -s $A/ui/click -d '{"selector":{"name":"nav-folders"}}'
   curl -s $A/ui/type -d '{"selector":{"name":"newFolderName"},"value":"Documents"}'
   curl -s $A/ui/click -d '{"selector":{"name":"createFolder"}}'
   curl -s $B/ui/click -d '{"selector":{"name":"nav-folders"}}'
   for n in a b; do
     [ $n = a ] && U=$A || U=$B
     curl -s $U/ui/type -d "{\"selector\":{\"name\":\"mountPath\"},\"value\":\"$T/mount-$n\"}"
     curl -s $U/ui/click -d '{"selector":{"name":"mountFolders"}}'
     curl -s $U/ui/wait -d '{"selector":{"name":"mountStatus"},"containsText":"Available at"}'
   done
   FA=$T/mount-a/alice/Documents; FB=$T/mount-b/alice/Documents
   ```

   The folder appears on Device B after a moment. `$FA` and `$FB` are the directories used by the
   test cases.

Changes normally arrive at the other device within a second. After a connection problem, it can take
longer until the device is used again. "Sync now" on the **Profiles** page does this immediately,
and the page shows the last problem.

Use new database files for each scenario, and stop both processes before removing the test
directory. The folders are unmounted when a device stops.

### Interrupting the Connection

If the devices run on two computers, disconnect one of them from the network.

On a single computer running Linux, each device can run in its own network namespace. This does not
affect the network of the computer and does not require root permissions, if user namespaces are
enabled. Do the following in a shell started with `unshare -Urnm`:

```bash
mount -t tmpfs tmpfs /run; mkdir -p /run/netns
ip netns add a; ip netns add b
ip link add eth0 netns a type veth peer name eth0 netns b
i=1; for n in a b; do
  ip -n $n link set lo up; ip -n $n addr add 10.9.0.$i/24 dev eth0; ip -n $n link set eth0 up
  ip -n $n route add default dev eth0
  # limits the bandwidth, so transfers take long enough to be interrupted
  ip netns exec $n tc qdisc add dev eth0 root tbf rate 30mbit burst 64k latency 200ms
  i=$((i+1))
done
```

Start each device using `ip netns exec a sh -c '...'`. Execute the following first in the same
`sh`, so the interface is considered to be a physical one:

```bash
mount -t tmpfs tmpfs /sys/class/net; mkdir -p /sys/class/net/eth0/device
```

Each device also has its own mounts. To access the files, put `/proc/PID/root` in front of the
directories, with the process id of the device.

The SwingDrive of a device can only be reached using `ip netns exec a curl ...`. Both devices can
use the same port. To interrupt and restore the connection:

```bash
ip -n a link set eth0 down
ip -n a link set eth0 up; ip -n a route replace default dev eth0
```

## Index

| Test ID     | Area            | File                                                                                                             |
| ----------- | --------------- | ---------------------------------------------------------------------------------------------------------------- |
| SYNC-01     | Synchronization | [sync-01-basic-profile-file-synchronization.md](sync-01-basic-profile-file-synchronization.md)                   |
| SYNC-02     | Synchronization | [sync-02-file-modification-and-deletion-propagation.md](sync-02-file-modification-and-deletion-propagation.md)   |
| PERSIST-01  | Persistence     | [persist-01-device-state-recovery-after-restart.md](persist-01-device-state-recovery-after-restart.md)           |
| PERSIST-02  | Persistence     | [persist-02-storage-consistency-check.md](persist-02-storage-consistency-check.md)                               |
| CONFLICT-01 | Consistency     | [conflict-01-concurrent-file-modification.md](conflict-01-concurrent-file-modification.md)                       |
| CONFLICT-02 | Consistency     | [conflict-02-concurrent-contact-field-updates.md](conflict-02-concurrent-contact-field-updates.md)               |
| STORAGE-01  | Storage         | [storage-01-large-file-handling-inline-vs-extent.md](storage-01-large-file-handling-inline-vs-extent.md)         |
| STORAGE-02  | Storage         | [storage-02-concurrent-fuse-and-device-lock-access.md](storage-02-concurrent-fuse-and-device-lock-access.md)     |
| SHARE-01    | Collaboration   | [share-01-shared-folder-role-enforcement.md](share-01-shared-folder-role-enforcement.md)                         |
| SHARE-02    | Collaboration   | [share-02-shared-folder-label-collision.md](share-02-shared-folder-label-collision.md)                           |
| FAILURE-01  | Resilience      | [failure-01-sync-recovery-after-network-interruption.md](failure-01-sync-recovery-after-network-interruption.md) |
| FAILURE-02  | Resilience      | [failure-02-abrupt-process-termination.md](failure-02-abrupt-process-termination.md)                             |
