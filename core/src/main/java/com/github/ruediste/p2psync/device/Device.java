package com.github.ruediste.p2psync.device;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.DeviceState.LocalUser;
import com.github.ruediste.p2psync.folder.FolderService;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.DraftService;
import com.github.ruediste.p2psync.message.MessageDeliveryAppCtrl;
import com.github.ruediste.p2psync.message.MessageReceptionService;
import com.github.ruediste.p2psync.message.MessageService;
import com.github.ruediste.p2psync.message.PartialMessageService;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationsProto;
import com.github.ruediste.p2psync.proto.Device.FolderSettingsProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.SaveArgs;
import com.github.ruediste.p2psync.user.DeviceUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;

public class Device implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Device.class);

    DataStorage storage;

    SaveArgs saveArgs;
    DeviceState deviceState;

    /**
     * Triggered after the device state was modified by {@link #modify(Supplier)} or
     * the delivery status of a message changed. The listeners are called on the
     * modifying thread, so they must not block or wait for other threads.
     */
    public final Event<Device> changed = new Event<>();

    /**
     * Triggered on a separate thread after the device was blocked, with the error
     * which occurred. See {@link #blockedBy()}.
     */
    public final Event<Throwable> blocked = new Event<>();

    /**
     * Triggered after a user was imported, on the importing thread without holding
     * the device lock. The listeners must not block.
     */
    public final Event<UserId> userImported = new Event<>();

    /** See {@link #name()}. */
    private String name;
    private Path databaseFile;
    private boolean closed;
    /** Whether a modification is running. */
    private boolean modifying;
    private volatile Throwable blockedBy;

    final PartialMessageService partialMessages = new PartialMessageService(this);
    /** Receiving messages for the users. */
    public final MessageReceptionService messageReception = new MessageReceptionService(this, partialMessages);
    /** Writing the drafts of the users. */
    public final DraftService drafts = new DraftService(this, partialMessages);
    /** Sending the messages of the users. */
    public final MessageService messages = new MessageService(this, partialMessages, messageReception);

    /** Managing the shared folders of the users. */
    public final FolderService folders = new FolderService(this);
    /**
     * Triggered at the beginning of {@link #close()}, without holding the device
     * lock.
     * The device can still be used by the listeners.
     */
    public final Event<Device> closing = new Event<>();
    /** Triggered after this device has started to join or leave folders. */
    public final Event<Device> foldersChanged = new Event<>();

    {
        changed.addListener(ignored -> folders.update());
    }

    /**
     * Guards starting and stopping {@link #network}. Acquired before the device lock,
     * never after it.
     */
    private final Object networkLock = new Object();
    private volatile DeviceNetwork network;

    /** Like {@link #start(String, String)}, using the name of the computer. */
    public void start(String deviceDbFile) {
        start(deviceDbFile, hostName());
    }

    /** @param name see {@link #name()} */
    public synchronized void start(String deviceDbFile, String name) {
        this.name = name;
        databaseFile = Path.of(deviceDbFile).toAbsolutePath();
        storage = new DataStorage();
        deviceState = new DeviceState(storage);
        storage.newFileInitialized.addListener(ignored -> deviceState.initializeNewStorage());
        storage.open(deviceDbFile);
        deviceState.load();
        partialMessages.removeAbandoned(true);
        modifySilently(() -> {
            allFolders().forEach(SharedFolderSyncUnit::removeAllPending);
            return null;
        });
    }

    /** Saves the device, without modifying it before. */
    public void save() {
        modifySilently(() -> null);
    }

    /** The id of this device, derived from the device key pair. */
    public synchronized DeviceId deviceId() {
        return deviceState.deviceId;
    }

    /**
     * The name of the computer or phone. Tells the user which device is which, but is
     * not
     * necessarily unique.
     */
    public synchronized String name() {
        return name;
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            LOG.debug("The host name cannot be determined", e);
            return "Unknown computer";
        }
    }

    /** The users of this device, in storage order. */
    public synchronized List<LocalUser> localUsers() {
        return deviceState.localUsers();
    }

    /** The file containing all data of this device. */
    public synchronized Path databaseFile() {
        return databaseFile;
    }

    /** The user configurations of this device, in storage order. */
    public synchronized List<DeviceUserConfigurationProto> userConfigurations() {
        return deviceState.deviceUserConfigurations.getConfigsList();
    }

    /**
     * Creates a new user with a newly generated key pair and saves the device.
     *
     * @return the id of the new user
     */
    public synchronized UserId createUser(String label) {
        Objects.requireNonNull(label, "label");
        var config = DeviceUserConfigs.generate(label);
        var userId = DeviceUserConfigs.userId(config);
        return modifySilently(() -> {
            addUserSyncUnit(userId, config, false);
            updateUserConfigurations(deviceState.deviceUserConfigurations.toBuilder().addConfigs(config).build());
            return userId;
        });
    }

    /**
     * Sets the label of the user with the given id and saves the device.
     *
     * @throws IllegalArgumentException if this device has no such user
     */
    public synchronized void setUserLabel(UserId userId, String label) {
        Objects.requireNonNull(label, "label");
        modifySilently(() -> {
            int index = userIndex(userId);
            var configs = deviceState.deviceUserConfigurations.toBuilder();
            configs.setConfigs(index, configs.getConfigs(index).toBuilder().setUserLabel(label));
            updateUserConfigurations(configs.build());
            return null;
        });
    }

    /**
     * Removes the user with the given id, including its key pair and its USER
     * sync unit, and saves the device. Unless the key pair was exported, the user
     * identity is lost.
     *
     * @throws IllegalArgumentException if this device has no such user
     */
    public synchronized void removeUser(UserId userId) {
        modifySilently(() -> {
            removeUserData(userId);
            return null;
        });
    }

    /**
     * Like {@link #removeUser}, but has to be called within
     * {@link #modify(Supplier)}. The folders no other user takes part in are
     * removed
     * too.
     */
    public void removeUserData(UserId userId) {
        int index = userIndex(userId);
        allFolders().filter(unit -> folderLocalUsers(unit.id).equals(Set.of(userId))).map(unit -> unit.id)
                .toList().forEach(this::removeFolderUnit);
        var syncUnitId = UserSyncUnit.syncUnitId(userId);
        if (deviceState.syncUnits.remove(syncUnitId) != null)
            deviceState.removedSyncUnits.add(syncUnitId);
        updateUserConfigurations(deviceState.deviceUserConfigurations.toBuilder().removeConfigs(index).build());
    }

    /**
     * Marks a user as being removed, see {@link FolderService#startRemovingUser}.
     * Has to be called within {@link #modify(Supplier)}.
     *
     * @param onlyCopy whether no other device has the data of the user
     */
    public void markUserRemoving(UserId userId, boolean onlyCopy) {
        int index = userIndex(userId);
        var configs = deviceState.deviceUserConfigurations.toBuilder();
        configs.getConfigsBuilder(index).setRemoving(true).setOnlyCopy(onlyCopy);
        updateUserConfigurations(configs.build());
    }

    /** Reverts {@link #markUserRemoving}. */
    public void cancelUserRemoving(UserId userId) {
        int index = userIndex(userId);
        var configs = deviceState.deviceUserConfigurations.toBuilder();
        configs.getConfigsBuilder(index).clearRemoving().clearOnlyCopy();
        updateUserConfigurations(configs.build());
    }

    /**
     * Exports the key pair and label of the user with the given id. The result
     * contains the unencrypted private key and can be passed to
     * {@link #importUserKeyPair(byte[])} on another device.
     *
     * @throws IllegalArgumentException if this device has no such user
     */
    public synchronized byte[] exportUserKeyPair(UserId userId) {
        checkNotBlocked();
        return DeviceUserConfigs.serialize(deviceState.deviceUserConfigurations.getConfigs(userIndex(userId)));
    }

    /**
     * Imports a key pair exported by {@link #exportUserKeyPair(UserId)} as a new
     * user of this device and saves the device.
     *
     * <p>
     * The user's USER sync unit already exists on the devices hosting the user. This
     * device joins it by retrieving a snapshot and the later operations from one of
     * them as soon as the network is running and such a device is available, see
     * {@code doc/core-concepts.md}. Until this has been completed,
     * {@link #hasUserSyncUnit(UserId)} is false and the user's data, such as the
     * contacts, is not available. Must not be called while holding the device lock.
     *
     * @return the id of the imported user
     * @throws IllegalArgumentException if the data is invalid or the user already
     *                                  exists on this device
     */
    public UserId importUserKeyPair(byte[] data) {
        var config = DeviceUserConfigs.parse(data);
        var userId = DeviceUserConfigs.userId(config);
        modifySilently(() -> {
            if (findUserIndex(userId) >= 0)
                throw new IllegalArgumentException("User " + userId + " already exists on this device");
            addUserSyncUnit(userId, config, true);
            updateUserConfigurations(deviceState.deviceUserConfigurations.toBuilder().addConfigs(config).build());
            return null;
        });
        userImported.trigger(userId);
        return userId;
    }

    /**
     * Joins a sync unit again after this device has been removed from it. Until this
     * has been completed, its data is not available. The changes of this device
     * nobody has received are lost.
     *
     * @param unit     does nothing if this is not the current unit with its id
     * @param supplier the peer id of the device which knows about the removal
     */
    public void rejoinUnit(OperationBasedSyncUnit<?> unit, ByteString supplier) {
        modify(() -> {
            if (findAnyUnit(unit.id) != unit)
                return;
            var joining = unit.createSuccessor(name);
            joining.rejoin(unit, supplier);
            deviceState.syncUnits.put(unit.id, joining);
        });
    }

    // ------------------------------------------------------------------
    // Locking
    // ------------------------------------------------------------------

    /**
     * Runs a read access to the device state, such as a sync unit obtained by
     * {@link #userSyncUnit(UserId)}, while holding the device lock.
     */
    public synchronized <T> T read(Supplier<T> reader) {
        checkOpen();
        return reader.get();
    }

    /**
     * Runs a modification of the device state, such as changing a sync unit
     * obtained by {@link #userSyncUnit(UserId)}, while holding the device lock, and
     * saves the device if the modification completes normally.
     *
     * <p>
     * The modification has to validate everything before changing something. An
     * exception thrown before the first change is passed on without consequences.
     * If it is thrown later, or if saving fails, the state in memory is not usable
     * anymore, so the device is blocked, see {@link #blockedBy()}.
     *
     * <p>
     * Must not be called by another modification, as this would save the incomplete
     * changes of the outer one.
     */
    public <T> T modify(Supplier<T> modification) {
        T result = modifySilently(modification);
        changed.trigger(this);
        return result;
    }

    /**
     * Like {@link #modify(Supplier)}, but does not trigger {@link #changed}. Used
     * for changes which are not visible, such as those of partial messages.
     */
    public synchronized <T> T modifySilently(Supplier<T> modification) {
        checkOpen();
        if (modifying)
            throw new IllegalStateException("Modifications must not be nested");
        modifying = true;
        long changeCount = storage.changeCount();
        boolean saving = false;
        try {
            T result = modification.get();
            saving = true;
            deviceState.save(saveArgs);
            storage.commit();
            return result;
        } catch (Throwable e) {
            if (saving || storage.changeCount() != changeCount || deviceState.hasUnsavedChanges())
                block(e);
            throw e;
        } finally {
            modifying = false;
        }
    }

    private void block(Throwable error) {
        blockedBy = error;
        LOG.error("A modification failed after changing the device state, the device is blocked", error);
        // the network cannot be stopped while holding the device lock
        AppThreads.start("device-blocked", () -> {
            try {
                blocked.trigger(error);
            } finally {
                stopNetwork();
            }
        });
    }

    /**
     * The error which blocked the device, or {@code null} if it is working. The state
     * in memory of a blocked device contains incomplete changes. They must neither be
     * used nor saved, so every access fails with a {@link DeviceBlockedException} and
     * the network is stopped. The database still contains the state before the
     * failed modification, which is loaded when the device is started again.
     */
    public Throwable blockedBy() {
        return blockedBy;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    private void checkNotBlocked() {
        if (blockedBy != null)
            throw new DeviceBlockedException(blockedBy);
    }

    private void checkOpen() {
        if (closed)
            throw new IllegalStateException("The device has been closed");
        checkNotBlocked();
    }

    /** See {@link #modify(Supplier)}. */
    public void modify(Runnable modification) {
        modify(() -> {
            modification.run();
            return null;
        });
    }

    // ------------------------------------------------------------------
    // Hosted users
    // ------------------------------------------------------------------

    /**
     * The private keys of those of the given users which are hosted by this device,
     * even if their USER sync unit is not available yet.
     */
    public synchronized List<PrivKey> hostedUserKeys(Collection<UserId> userIds) {
        checkNotBlocked();
        return userIds.stream().filter(userId -> findUserIndex(userId) >= 0)
                .map(userId -> deviceState.userKey(userId)).toList();
    }

    /**
     * The USER sync units which are available on this device, thus neither being
     * joined nor left.
     */
    public Stream<UserSyncUnit> userSyncUnits() {
        return allUserSyncUnits().filter(Device::isAvailable);
    }

    private Stream<UserSyncUnit> allUserSyncUnits() {
        return deviceState.syncUnits.values().stream()
                .filter(UserSyncUnit.class::isInstance).map(UserSyncUnit.class::cast);
    }

    /**
     * The sync units of all types which are available on this device, thus neither
     * being joined nor left.
     */
    public Stream<OperationBasedSyncUnit<?>> units() {
        return allUnits().filter(unit -> isAvailable(unit) && !unit.isExcluded());
    }

    /**
     * Like {@link #units()}, including the others. Only used to synchronize them.
     */
    public Stream<OperationBasedSyncUnit<?>> allUnits() {
        return deviceState.syncUnits.values().stream().map(unit -> (OperationBasedSyncUnit<?>) unit);
    }

    /**
     * The sync unit with the given id, or {@code null} if this device does not have
     * it. Also returns a unit which is being joined, or which this device has left.
     * Only used to synchronize it.
     */
    public OperationBasedSyncUnit<?> findAnyUnit(FullGuid id) {
        return (OperationBasedSyncUnit<?>) deviceState.syncUnits.get(id);
    }

    /**
     * The USER sync unit of a user, or {@code null} if it is not available on this
     * device, also while it is being joined. Much faster than searching the user
     * configurations, which derives the user ids from the private keys.
     */
    public UserSyncUnit findUserSyncUnit(UserId userId) {
        UserSyncUnit unit = findAnyUserSyncUnit(userId);
        return unit == null || !isAvailable(unit) ? null : unit;
    }

    private static boolean isAvailable(OperationBasedSyncUnit<?> unit) {
        return !unit.isJoining() && !unit.hasLeft();
    }

    /**
     * Like {@link #findUserSyncUnit(UserId)}, but also returns a unit which is
     * being joined, or which this device has left. Only used to synchronize it.
     */
    public UserSyncUnit findAnyUserSyncUnit(UserId userId) {
        return (UserSyncUnit) deviceState.syncUnits.get(UserSyncUnit.syncUnitId(userId));
    }

    // ------------------------------------------------------------------
    // Folders
    // ------------------------------------------------------------------

    /** Which folders are downloaded. */
    public FolderSettingsProto folderSettings() {
        return deviceState.deviceUserConfigurations.getFolders();
    }

    /** Has to be called within {@link #modify(Supplier)}. */
    public void setFolderSettings(FolderSettingsProto settings) {
        updateUserConfigurations(deviceState.deviceUserConfigurations.toBuilder().setFolders(settings).build());
    }

    /** The users of this device who have the folder in their list. */
    public Set<UserId> folderLocalUsers(FullGuid id) {
        return deviceState.folderUsers.localUsers(id);
    }

    /**
     * The sync units of the folders on this device, also those which are being joined
     * or which this device has left.
     */
    public Stream<SharedFolderSyncUnit> allFolders() {
        return deviceState.syncUnits.values().stream()
                .filter(SharedFolderSyncUnit.class::isInstance).map(SharedFolderSyncUnit.class::cast);
    }

    /**
     * The sync unit of a shared folder, or {@code null} if it is not available on
     * this device, also while it is being joined. It can be excluded, see
     * {@link OperationBasedSyncUnit#isExcluded()}.
     */
    public SharedFolderSyncUnit findFolder(FullGuid id) {
        return findAnyUnit(id) instanceof SharedFolderSyncUnit unit && isAvailable(unit) ? unit : null;
    }

    /**
     * Creates the sync unit of a new folder. Has to be called within
     * {@link #modify(Supplier)}, which also has to add it to the folders of the
     * user.
     */
    public SharedFolderSyncUnit createFolder(UserId creator) {
        checkUserExists(creator);
        return addFolder(SharedFolderSyncUnit.newId(creator), false);
    }

    /**
     * Starts joining a folder which exists on other devices. Has to be called within
     * {@link #modify(Supplier)}. Does nothing if this device has the folder already.
     */
    public void joinFolder(FullGuid id) {
        if (findAnyUnit(id) == null)
            addFolder(id, true);
    }

    /**
     * Removes the sync unit of a folder, including the files, and saves the device.
     *
     * @throws IllegalArgumentException if this device does not have the folder
     */
    public void removeFolder(FullGuid id) {
        modify(() -> {
            if (!(findAnyUnit(id) instanceof SharedFolderSyncUnit))
                throw new IllegalArgumentException("Unknown folder " + id);
            removeFolderUnit(id);
        });
    }

    /**
     * Like {@link #removeFolder}, but has to be called within
     * {@link #modify(Supplier)}.
     */
    public void removeFolderUnit(FullGuid id) {
        deviceState.syncUnits.remove(id);
        deviceState.removedSyncUnits.add(id);
    }

    private SharedFolderSyncUnit addFolder(FullGuid id, boolean joining) {
        var unit = SharedFolderSyncUnit.create(storage, id, deviceState.folderUsers, joining, name);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, unit);
        return unit;
    }

    // ------------------------------------------------------------------
    // Network
    // ------------------------------------------------------------------

    /**
     * Connects this device to the network: accepts connections of other devices,
     * discovers them if configured, and delivers pending messages. Blocks until
     * the network is running; must not be called while holding the device lock.
     *
     * @throws IllegalStateException if the network is running already or cannot be
     *                               started
     */
    public void startNetwork(NetworkConfig config) {
        synchronized (networkLock) {
            if (network != null)
                throw new IllegalStateException("The network has been started already");
            PrivKey key;
            synchronized (this) {
                if (closed || deviceState == null)
                    throw new IllegalStateException("The device is not running");
                checkNotBlocked();
                key = deviceState.devicePrivateKey;
            }
            var starting = new DeviceNetwork(this, key, config);
            starting.start();
            network = starting;
        }
    }

    /**
     * Disconnects this device from the network. Does nothing if it is not connected.
     */
    public void stopNetwork() {
        synchronized (networkLock) {
            DeviceNetwork stopping = network;
            network = null;
            if (stopping != null)
                stopping.close();
        }
    }

    /** The network of this device, or {@code null} if it is not running. */
    public DeviceNetwork network() {
        return network;
    }

    /**
     * The delivery of messages to other devices, or {@code null} if the network is
     * not running.
     */
    public MessageDeliveryAppCtrl messageDelivery() {
        DeviceNetwork current = network;
        return current == null ? null : current.messageDelivery;
    }

    /**
     * Whether the USER sync unit of the given user is available on this device. It
     * is available for a user created on this device, but not for an imported user
     * until the device has joined the sync unit.
     *
     * @throws IllegalArgumentException if this device has no such user
     */
    public synchronized boolean hasUserSyncUnit(UserId userId) {
        if (findUserSyncUnit(userId) != null)
            return true;
        checkUserExists(userId);
        return false;
    }

    /**
     * The USER sync unit of a user of this device. Access it within
     * {@link #read(Supplier)} or {@link #modify(Supplier)} only.
     *
     * @throws IllegalArgumentException if this device has no such user
     * @throws IllegalStateException    if the sync unit is not available, see
     *                                  {@link #hasUserSyncUnit(UserId)}
     */
    public synchronized UserSyncUnit userSyncUnit(UserId userId) {
        UserSyncUnit unit = findUserSyncUnit(userId);
        if (unit == null) {
            checkUserExists(userId);
            throw new IllegalStateException("The data of user " + userId
                    + " is not available on this device yet: the device has not joined the user's sync unit");
        }
        return unit;
    }

    /** Creates the USER sync unit of a new user of this device. */
    private void addUserSyncUnit(UserId userId, DeviceUserConfigurationProto config, boolean joining) {
        var id = UserSyncUnit.syncUnitId(userId);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, UserSyncUnit.create(storage, userId,
                DeviceUserConfigs.privateKey(config.getKeyPair()), joining, name));
    }

    private void updateUserConfigurations(DeviceUserConfigurationsProto configs) {
        deviceState.deviceUserConfigurations = configs;
        deviceState.deviceUserConfigurationsChanged = true;
        deviceState.localUsersChanged();
    }

    /** @throws IllegalArgumentException if this device has no such user */
    private void checkUserExists(UserId userId) {
        userIndex(userId);
    }

    private int userIndex(UserId userId) {
        int index = findUserIndex(userId);
        if (index < 0)
            throw new IllegalArgumentException("Unknown user " + userId);
        return index;
    }

    private int findUserIndex(UserId userId) {
        Objects.requireNonNull(userId, "userId");
        var configs = deviceState.deviceUserConfigurations.getConfigsList();
        for (int i = 0; i < configs.size(); i++) {
            if (DeviceUserConfigs.userId(configs.get(i)).equals(userId))
                return i;
        }
        return -1;
    }

    @Override
    public void close() {
        try {
            closing.trigger(this);
            stopNetwork();
        } finally {
            synchronized (this) {
                closed = true;
                if (storage != null)
                    storage.close();
            }
        }
    }
}
