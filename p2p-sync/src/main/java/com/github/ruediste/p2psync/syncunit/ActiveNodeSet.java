package com.github.ruediste.p2psync.syncunit;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;

/**
 * Replicated set of active node IDs of one SyncUnit, versioned by the last
 * writing node ID and a Lamport clock so peers exchange it only when their
 * versions differ.
 *
 * <p>
 * Removing a node uses a three-phase confirmation protocol so every active node
 * has retrieved the leaving node's operations before it disappears:
 * <ul>
 * <li>{@link Phase#A}: the node is still active while the others confirm they
 * have seen operations up to its last clock.</li>
 * <li>{@link Phase#B}: once all confirmed, the node is removed from
 * {@link #nodes} and recorded in {@link #removedNodes}; the others confirm the
 * removal.</li>
 * <li>{@link Phase#I}: the removal is complete and the process remains as a
 * tombstone until the next update round clears it.</li>
 * </ul>
 */
public final class ActiveNodeSet {
    public enum Phase {
        A, B, I
    }

    public static final class Version {
        public final NodeId nodeId;
        public final long clock;

        Version(NodeId nodeId, long clock) {
            this.nodeId = nodeId;
            this.clock = clock;
        }

        boolean sameAs(Version other) {
            return other != null && clock == other.clock && nodeId.equals(other.nodeId);
        }
    }

    public static final class LeavingProcess {
        public Phase phase;
        public String processId;
        public NodeId leavingNodeId;
        public long lastOperationClock;
        public NodeId lastOperationClockSourceNode;
        public final Set<NodeId> confirmedBy = new TreeSet<>();

        public LeavingProcess copy() {
            var result = new LeavingProcess();
            result.phase = phase;
            result.processId = processId;
            result.leavingNodeId = leavingNodeId;
            result.lastOperationClock = lastOperationClock;
            result.lastOperationClockSourceNode = lastOperationClockSourceNode;
            result.confirmedBy.addAll(confirmedBy);
            return result;
        }
    }

    public Version version;
    public LeavingProcess leavingProcess;
    public final Set<NodeId> nodes = new TreeSet<>();
    public final Set<NodeId> removedNodes = new TreeSet<>();

    public ActiveNodeSet copy() {
        var result = new ActiveNodeSet();
        result.version = version;
        result.leavingProcess = leavingProcess == null ? null : leavingProcess.copy();
        result.nodes.addAll(nodes);
        result.removedNodes.addAll(removedNodes);
        return result;
    }

    public void setVersion(NodeId nodeId, long clock) {
        version = new Version(nodeId, clock);
    }

    public Sync.ActiveNodeSetStateProto toProto() {
        var result = Sync.ActiveNodeSetStateProto.newBuilder();
        if (version != null)
            result.setVersionNodeId(ByteString.copyFrom(version.nodeId.bytes()))
                    .setVersionClock(version.clock);
        nodes.forEach(id -> result.addNodeIds(ByteString.copyFrom(id.bytes())));
        removedNodes.forEach(id -> result.addRemovedNodeIds(ByteString.copyFrom(id.bytes())));
        if (leavingProcess != null) {
            var process = leavingProcess;
            var saved = Sync.LeavingProcessStateProto.newBuilder()
                    .setPhase(process.phase.ordinal())
                    .setProcessId(process.processId)
                    .setLeavingNodeId(ByteString.copyFrom(process.leavingNodeId.bytes()))
                    .setLastOperationClock(process.lastOperationClock)
                    .setLastOperationClockSourceNode(ByteString.copyFrom(process.lastOperationClockSourceNode.bytes()));
            process.confirmedBy.forEach(id -> saved.addConfirmedBy(ByteString.copyFrom(id.bytes())));
            result.setLeavingProcess(saved);
        }
        return result.build();
    }

    /** Adds the persisted state to this (normally empty) set. */
    public void loadFrom(Sync.ActiveNodeSetStateProto stored) {
        if (stored.getVersionClock() != 0 || !stored.getVersionNodeId().isEmpty())
            setVersion(NodeId.fromBytes(stored.getVersionNodeId().toByteArray()), stored.getVersionClock());
        stored.getNodeIdsList().forEach(id -> nodes.add(NodeId.fromBytes(id.toByteArray())));
        stored.getRemovedNodeIdsList().forEach(id -> removedNodes.add(NodeId.fromBytes(id.toByteArray())));
        if (stored.hasLeavingProcess()) {
            var saved = stored.getLeavingProcess();
            int phase = saved.getPhase();
            if (phase < 0 || phase >= Phase.values().length)
                throw new IllegalStateException("Invalid persisted leaving phase");
            var process = new LeavingProcess();
            process.phase = Phase.values()[phase];
            process.processId = saved.getProcessId();
            process.leavingNodeId = saved.getLeavingNodeId().isEmpty() ? null
                    : NodeId.fromBytes(saved.getLeavingNodeId().toByteArray());
            process.lastOperationClock = saved.getLastOperationClock();
            process.lastOperationClockSourceNode = saved.getLastOperationClockSourceNode().isEmpty() ? null
                    : NodeId.fromBytes(saved.getLastOperationClockSourceNode().toByteArray());
            saved.getConfirmedByList().forEach(id -> process.confirmedBy.add(NodeId.fromBytes(id.toByteArray())));
            leavingProcess = process;
        }
    }

    public boolean mergeFrom(ActiveNodeSet other, NodeId localNodeId, NodeId senderNodeId, LongSupplier nextClock) {
        if (senderNodeId == null)
            return false;
        if (!nodes.contains(senderNodeId) && !other.nodes.contains(senderNodeId))
            return false;
        if (version != null && version.sameAs(other.version))
            return false;

        boolean changed = false;
        LeavingProcess mine = leavingProcess;
        LeavingProcess theirs = other.leavingProcess;
        boolean removedByOtherProcess = theirs != null
                && removedNodes.contains(theirs.leavingNodeId)
                && (mine == null || !mine.processId.equals(theirs.processId));
        if (theirs != null && (!isConsistentProcess(theirs, other.nodes) || removedByOtherProcess))
            theirs = null;
        if (theirs != null) {
            if (mine == null) {
                leavingProcess = theirs.copy();
                changed = true;
            } else if (!mine.processId.equals(theirs.processId)) {
                boolean newProcessSupersedesTombstone = mine.phase == Phase.A && theirs.phase == Phase.I;
                if (mine.phase == Phase.I && theirs.phase == Phase.A) {
                    leavingProcess = theirs.copy();
                    changed = true;
                } else if (!newProcessSupersedesTombstone && theirs.phase.ordinal() > mine.phase.ordinal()) {
                    leavingProcess = theirs.copy();
                    changed = true;
                } else if (theirs.phase == mine.phase && mine.processId.compareTo(theirs.processId) > 0) {
                    leavingProcess = theirs.copy();
                    changed = true;
                }
            } else if (theirs.phase.ordinal() > mine.phase.ordinal()) {
                if (theirs.lastOperationClock >= mine.lastOperationClock) {
                    leavingProcess = theirs.copy();
                    changed = true;
                }
            } else if (theirs.phase == mine.phase) {
                if (mine.confirmedBy.addAll(theirs.confirmedBy))
                    changed = true;
                if (theirs.lastOperationClock > mine.lastOperationClock) {
                    mine.lastOperationClock = theirs.lastOperationClock;
                    mine.lastOperationClockSourceNode = theirs.lastOperationClockSourceNode;
                    mine.confirmedBy.clear();
                    mine.confirmedBy.addAll(theirs.confirmedBy);
                    changed = true;
                }
            }
        }

        boolean strictSuperset = other.nodes.containsAll(nodes) && other.nodes.size() > nodes.size();
        LeavingProcess process = leavingProcess;
        boolean phaseB = process != null && process.phase == Phase.B;
        if (!phaseB) {
            for (NodeId node : other.nodes) {
                if (!removedNodes.contains(node) && nodes.add(node))
                    changed = true;
            }
        }
        if (process != null && process.phase != Phase.A) {
            removedNodes.add(process.leavingNodeId);
            if (nodes.remove(process.leavingNodeId))
                changed = true;
        }

        if (changed) {
            if (strictSuperset && other.version != null && nodes.equals(other.nodes)
                    && sameProcess(leavingProcess, other.leavingProcess))
                version = other.version;
            else
                setVersion(localNodeId, nextClock.getAsLong());
        }
        return changed;
    }

    private static boolean isConsistentProcess(LeavingProcess process, Set<NodeId> otherNodes) {
        if (process.processId == null || process.processId.isBlank()
                || process.leavingNodeId == null || process.lastOperationClockSourceNode == null)
            return false;
        if (process.confirmedBy.contains(process.leavingNodeId))
            return false;
        if (!otherNodes.containsAll(process.confirmedBy))
            return false;
        switch (process.phase) {
            case A -> {
                return otherNodes.contains(process.leavingNodeId);
            }
            case B, I -> {
                if (otherNodes.contains(process.leavingNodeId))
                    return false;
                return process.lastOperationClockSourceNode.equals(process.leavingNodeId)
                        || otherNodes.contains(process.lastOperationClockSourceNode);
            }
        }
        return false;
    }

    private static boolean sameProcess(LeavingProcess left, LeavingProcess right) {
        if (left == null || right == null)
            return left == right;
        return left.phase == right.phase
                && Objects.equals(left.processId, right.processId)
                && Objects.equals(left.leavingNodeId, right.leavingNodeId)
                && left.lastOperationClock == right.lastOperationClock
                && Objects.equals(left.lastOperationClockSourceNode, right.lastOperationClockSourceNode)
                && left.confirmedBy.equals(right.confirmedBy);
    }

    public boolean startLeaving(NodeId leavingNodeId, String processId, Map<String, Long> maxOperationClock,
            NodeId localNodeId, LongSupplier nextClock) {
        if (removedNodes.contains(leavingNodeId))
            return false;
        var existing = leavingProcess;
        if (existing != null && existing.phase != Phase.I && existing.processId.compareTo(processId) <= 0)
            return false;
        var process = new LeavingProcess();
        process.phase = Phase.A;
        process.processId = processId;
        process.leavingNodeId = leavingNodeId;
        process.lastOperationClock = maxOperationClock.getOrDefault(leavingNodeId.hex(), 0L);
        process.lastOperationClockSourceNode = leavingNodeId;
        leavingProcess = process;
        setVersion(localNodeId, nextClock.getAsLong());
        return true;
    }

    public boolean updateLeaving(NodeId localNodeId, Map<String, Long> maxOperationClock, LongSupplier nextClock) {
        var process = leavingProcess;
        if (process == null)
            return false;
        if (process.phase == Phase.I) {
            // Phase I is the completed tombstone. Returning to idle clears it so the
            // set no longer carries a terminal leaving process forever.
            leavingProcess = null;
            setVersion(localNodeId, nextClock.getAsLong());
            return true;
        }
        if (process.leavingNodeId.equals(localNodeId))
            return false;

        boolean changed = false;
        if (!nodes.contains(process.lastOperationClockSourceNode)) {
            process.lastOperationClock = maxOperationClock.getOrDefault(process.leavingNodeId.hex(), 0L);
            process.lastOperationClockSourceNode = localNodeId;
            process.confirmedBy.clear();
            changed = true;
        }

        long localClock = maxOperationClock.getOrDefault(process.leavingNodeId.hex(), 0L);
        if (localClock < process.lastOperationClock) {
            if (changed)
                setVersion(localNodeId, nextClock.getAsLong());
            return changed;
        }
        if (localClock > process.lastOperationClock) {
            process.lastOperationClock = localClock;
            process.confirmedBy.clear();
            changed = true;
        }
        if (process.confirmedBy.add(localNodeId))
            changed = true;

        var required = new TreeSet<>(nodes);
        required.remove(process.leavingNodeId);
        if (process.confirmedBy.containsAll(required)) {
            if (process.phase == Phase.A) {
                nodes.remove(process.leavingNodeId);
                removedNodes.add(process.leavingNodeId);
                process.phase = Phase.B;
                process.confirmedBy.clear();
                changed = true;
            } else if (process.phase == Phase.B) {
                process.phase = Phase.I;
                process.confirmedBy.clear();
                changed = true;
            }
        }
        if (changed)
            setVersion(localNodeId, nextClock.getAsLong());
        return changed;
    }
}