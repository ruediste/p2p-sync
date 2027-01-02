package com.github.ruediste.p2psync.device;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.adddevice.AddDeviceAppCtrl;
import com.github.ruediste.p2psync.adddevice.NewDeviceAppCtrl;
import com.github.ruediste.p2psync.device.DeviceState.LocalProfile;
import com.github.ruediste.p2psync.folder.SharedFolderService;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.DraftService;
import com.github.ruediste.p2psync.message.MessageDeliveryAppCtrl;
import com.github.ruediste.p2psync.message.MessageReceptionService;
import com.github.ruediste.p2psync.message.MessageService;
import com.github.ruediste.p2psync.message.PartialMessageService;
import com.github.ruediste.p2psync.photo.MissingPhotosAppCtrl;
import com.github.ruediste.p2psync.photo.MissingPhotosService;
import com.github.ruediste.p2psync.photo.PhotoAlbumService;
import com.github.ruediste.p2psync.photo.PhotoContentService;
import com.github.ruediste.p2psync.photo.PhotoContentStore;
import com.github.ruediste.p2psync.photo.PhotoOriginalsService;
import com.github.ruediste.p2psync.photo.PhotoOverviewService;
import com.github.ruediste.p2psync.photo.PhotoService;
import com.github.ruediste.p2psync.photo.PhotoSourceStore;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationsProto;
import com.github.ruediste.p2psync.proto.Device.SharedFolderSettingsProto;
import com.github.ruediste.p2psync.reception.DeviceUnitsService;
import com.github.ruediste.p2psync.reception.ReceptionOverviewService;
import com.github.ruediste.p2psync.sharing.SharedSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedUnitService;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.status.StatusService;
import com.github.ruediste.p2psync.status.SuggestionService;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.SaveArgs;
import com.github.ruediste.p2psync.terms.TermsService;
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
     * Triggered on a separate thread after the device was halted, with the error
     * which occurred. See {@link #haltedBy()}.
     */
    public final Event<Throwable> halted = new Event<>();

    /**
     * Triggered after a profile was imported, on the importing thread without holding
     * the device lock. The listeners must not block.
     */
    public final Event<ProfileId> profileImported = new Event<>();

    /** See {@link #name()}. */
    private String name;
    private Path databaseFile;
    private boolean closed;
    /** Whether a modification is running. */
    private boolean modifying;
    private volatile Throwable haltedBy;

    final PartialMessageService partialMessages = new PartialMessageService(this);
    /** Receiving messages for the profiles. */
    public final MessageReceptionService messageReception = new MessageReceptionService(this, partialMessages);
    /** Writing the drafts of the profiles. */
    public final DraftService drafts = new DraftService(this, partialMessages);
    /** Sending the messages of the profiles. */
    public final MessageService messages = new MessageService(this, partialMessages, messageReception);

    /** The full files and previews of the photos on this device. */
    public final PhotoContentService photoContents = new PhotoContentService(this);
    /** The photo libraries of the profiles. */
    public final PhotoService photos = new PhotoService(this, photoContents);
    /** The albums of the profiles. */
    public final PhotoAlbumService albums = new PhotoAlbumService(this, photos);
    /** Which photos are backed up. */
    public final PhotoOverviewService photoOverview = new PhotoOverviewService(this);
    public final PhotoOriginalsService photoOriginals = new PhotoOriginalsService(this);

    /** Which participants this device is in its units. */
    public final DeviceUnitsService deviceUnits = new DeviceUnitsService(this);

    /** Managing the shared folders of the profiles. */
    public final SharedFolderService folders = new SharedFolderService(this);
    /**
     * Triggered at the beginning of {@link #close()}, without holding the device
     * lock.
     * The device can still be used by the listeners.
     */
    public final Event<Device> closing = new Event<>();
    /** How current the devices of the profiles are. */
    public final ReceptionOverviewService reception = new ReceptionOverviewService(this);
    /** Which photos are missing on the devices of the profiles. */
    public final MissingPhotosAppCtrl missingPhotos = new MissingPhotosAppCtrl(this, new MissingPhotosService(this));
    /** Whether the data of the profiles is safe and up to date. */
    public final StatusService status = new StatusService(this);
    /** What the user could do next. */
    public final SuggestionService suggestions = new SuggestionService(this);
    public final TermsService terms = new TermsService(this);
    /** Adds another device to a profile of this one. */
    public final AddDeviceAppCtrl addDevice = new AddDeviceAppCtrl(this, Duration.ofMinutes(5));
    /** Adds this device to a profile of another one. */
    public final NewDeviceAppCtrl newDevice = new NewDeviceAppCtrl(this);
    /**
     * Triggered by {@link #start} before each unit of a file written by an earlier version of
     * the application is converted, which can take some time. The device cannot be used yet.
     */
    public final Event<MigrationProgress> migrating = new Event<>();
    /** Replaced in tests only. */
    StateMigrations stateMigrations = StateMigrations.DEFAULT;
    /** Triggered after this device has started to join or leave folders or albums. */
    public final Event<Device> foldersChanged = new Event<>();

    {
        changed.addListener(ignored -> {
            folders.update();
            albums.update();
            photos.update();
            deviceUnits.update();
        });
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

    /**
     * @param name see {@link #name()}
     * @throws com.github.ruediste.p2psync.storage.NewerVersionException if the application has
     *         to be updated to open the file. The device has to be closed if this fails
     */
    public synchronized void start(String deviceDbFile, String name) {
        this.name = name;
        databaseFile = Path.of(deviceDbFile).toAbsolutePath();
        storage = new DataStorage();
        deviceState = new DeviceState(storage);
        storage.newFileInitialized.addListener(ignored -> deviceState.initializeNewStorage());
        storage.open(deviceDbFile);
        stateMigrations.migrate(storage, deviceState, migrating::trigger);
        deviceState.load();
        partialMessages.removeAbandoned(true);
        modifySilently(() -> {
            allFolders().forEach(SharedFolderSyncUnit::removeAllPending);
            deviceState.photoContents.removeUnfinishedImports();
            units().filter(OperationBasedSyncUnit::needsVersionAnnouncement)
                    .forEach(OperationBasedSyncUnit::announceVersion);
            deviceUnits.record();
            return null;
        });
    }

    /** See {@link DataStorage#force()}. */
    public synchronized void force() {
        checkOpen();
        storage.force();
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

    /** The profiles of this device, in storage order. */
    public synchronized List<LocalProfile> localProfiles() {
        return deviceState.localProfiles();
    }

    /** The file containing all data of this device. */
    public synchronized Path databaseFile() {
        return databaseFile;
    }

    /** The profile configurations of this device, in storage order. */
    public synchronized List<DeviceProfileConfigurationProto> profileConfigurations() {
        return deviceState.deviceProfileConfigurations.getConfigsList();
    }

    /**
     * Creates a new profile with a newly generated access key and saves the device.
     *
     * @return the id of the new profile
     */
    public synchronized ProfileId createProfile(String name) {
        Objects.requireNonNull(name, "name");
        var config = DeviceProfileConfigs.generate(name);
        var profileId = DeviceProfileConfigs.profileId(config);
        return modifySilently(() -> {
            addProfileSyncUnit(profileId, config, false);
            addLibrary(profileId, DeviceProfileConfigs.privateKey(config.getAccessKey()), false);
            updateProfileConfigurations(deviceState.deviceProfileConfigurations.toBuilder().addConfigs(config).build());
            deviceUnits.record();
            return profileId;
        });
    }

    /**
     * Sets the name of the profile with the given id and saves the device.
     *
     * @throws IllegalArgumentException if this device has no such profile
     */
    public synchronized void setProfileName(ProfileId profileId, String name) {
        Objects.requireNonNull(name, "name");
        modifySilently(() -> {
            int index = profileIndex(profileId);
            var configs = deviceState.deviceProfileConfigurations.toBuilder();
            configs.setConfigs(index, configs.getConfigs(index).toBuilder().setProfileName(name));
            updateProfileConfigurations(configs.build());
            return null;
        });
    }

    /**
     * Removes the profile with the given id, including its access key, its PROFILE
     * sync unit and its photo library, and saves the device. Unless the access key was exported, the profile
     * identity is lost.
     *
     * @throws IllegalArgumentException if this device has no such profile
     */
    public synchronized void removeProfile(ProfileId profileId) {
        modifySilently(() -> {
            removeProfileData(profileId);
            return null;
        });
    }

    /**
     * Like {@link #removeProfile}, but has to be called within
     * {@link #modify(Supplier)}. The folders and albums no other profile takes part in are
     * removed
     * too.
     */
    public void removeProfileData(ProfileId profileId) {
        int index = profileIndex(profileId);
        sharedUnitsOnlyOf(profileId).map(unit -> unit.id).toList().forEach(this::removeUnitData);
        for (var id : List.of(ProfileSyncUnit.syncUnitId(profileId), PhotoSyncUnit.libraryId(profileId))) {
            if (deviceState.syncUnits.remove(id) != null)
                deviceState.removedSyncUnits.add(id);
        }
        updateProfileConfigurations(deviceState.deviceProfileConfigurations.toBuilder().removeConfigs(index).build());
    }

    /**
     * Marks a profile as being removed, see {@link SharedFolderService#startRemovingProfile}.
     * Has to be called within {@link #modify(Supplier)}.
     *
     * @param onlyCopy whether no other device has the data of the profile
     */
    public void markProfileRemoving(ProfileId profileId, boolean onlyCopy) {
        int index = profileIndex(profileId);
        var configs = deviceState.deviceProfileConfigurations.toBuilder();
        configs.getConfigsBuilder(index).setRemoving(true).setOnlyCopy(onlyCopy);
        updateProfileConfigurations(configs.build());
    }

    /** See {@link SuggestionService#hide}. Has to be called within {@link #modify(Supplier)}. */
    public void markSuggestionsHidden(ProfileId profileId) {
        int index = profileIndex(profileId);
        var configs = deviceState.deviceProfileConfigurations.toBuilder();
        configs.getConfigsBuilder(index).setSuggestionsHidden(true);
        updateProfileConfigurations(configs.build());
    }

    /** See {@link SuggestionService#hide}. */
    public synchronized boolean areSuggestionsHidden(ProfileId profileId) {
        return deviceState.deviceProfileConfigurations.getConfigs(profileIndex(profileId)).getSuggestionsHidden();
    }

    /** Reverts {@link #markProfileRemoving}. */
    public void cancelProfileRemoving(ProfileId profileId) {
        int index = profileIndex(profileId);
        var configs = deviceState.deviceProfileConfigurations.toBuilder();
        configs.getConfigsBuilder(index).clearRemoving().clearOnlyCopy();
        updateProfileConfigurations(configs.build());
    }

    /**
     * Exports the access key and name of the profile with the given id. The result
     * contains the unencrypted private key and can be passed to
     * {@link #importAccessKey(byte[])} on another device.
     *
     * @throws IllegalArgumentException if this device has no such profile
     */
    public synchronized byte[] exportAccessKey(ProfileId profileId) {
        checkNotHalted();
        return DeviceProfileConfigs.serialize(deviceState.deviceProfileConfigurations.getConfigs(
                profileIndex(profileId)));
    }

    /**
     * Imports an access key exported by {@link #exportAccessKey(ProfileId)} as a new
     * profile of this device and saves the device.
     *
     * <p>
     * The profile's PROFILE sync unit already exists on the devices hosting the profile. This
     * device joins it by retrieving a snapshot and the later operations from one of
     * them as soon as the network is running and such a device is available, see
     * {@code doc/core-concepts.md}. Until this has been completed,
     * {@link #hasProfileSyncUnit(ProfileId)} is false and the profile's data, such as the
     * contacts, is not available. Must not be called while holding the device lock.
     *
     * @return the id of the imported profile
     * @throws IllegalArgumentException if the data is invalid or the profile already
     *                                  exists on this device
     */
    public ProfileId importAccessKey(byte[] data) {
        var config = DeviceProfileConfigs.parse(data);
        var profileId = DeviceProfileConfigs.profileId(config);
        modifySilently(() -> {
            if (findProfileIndex(profileId) >= 0)
                throw new IllegalArgumentException("Profile " + profileId + " already exists on this device");
            addProfileSyncUnit(profileId, config, true);
            addLibrary(profileId, DeviceProfileConfigs.privateKey(config.getAccessKey()), true);
            updateProfileConfigurations(deviceState.deviceProfileConfigurations.toBuilder().addConfigs(config).build());
            return null;
        });
        profileImported.trigger(profileId);
        return profileId;
    }

    /**
     * Joins a sync unit again after this device has been removed from it. Until this
     * has been completed, its data is not available. The changes of this device
     * nobody has received are lost.
     *
     * @param unit     does nothing if this is not the current unit with its id
     * @param supplier the peer id of the device which knows about the removal
     * @param hosted   the profiles this device hosts
     */
    public void rejoinUnit(OperationBasedSyncUnit<?> unit, ByteString supplier, Set<ProfileId> hosted) {
        modify(() -> {
            if (findAnyUnit(unit.id) != unit)
                return;
            var joining = unit.createSuccessor(name);
            joining.rejoin(unit, supplier, hosted);
            deviceState.syncUnits.put(unit.id, joining);
        });
    }

    // ------------------------------------------------------------------
    // Locking
    // ------------------------------------------------------------------

    /**
     * Runs a read access to the device state, such as a sync unit obtained by
     * {@link #profileSyncUnit(ProfileId)}, while holding the device lock.
     */
    public synchronized <T> T read(Supplier<T> reader) {
        checkOpen();
        return reader.get();
    }

    /**
     * Runs a modification of the device state, such as changing a sync unit
     * obtained by {@link #profileSyncUnit(ProfileId)}, while holding the device lock, and
     * saves the device if the modification completes normally.
     *
     * <p>
     * The modification has to validate everything before changing something. An
     * exception thrown before the first change is passed on without consequences.
     * If it is thrown later, or if saving fails, the state in memory is not usable
     * anymore, so the device is halted, see {@link #haltedBy()}.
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
                halt(e);
            throw e;
        } finally {
            modifying = false;
        }
    }

    private void halt(Throwable error) {
        haltedBy = error;
        LOG.error("A modification failed after changing the device state, the device is halted", error);
        // the network cannot be stopped while holding the device lock
        AppThreads.start("device-halted", () -> {
            try {
                halted.trigger(error);
            } finally {
                stopNetwork();
            }
        });
    }

    /**
     * The error which halted the device, or {@code null} if it is working. The state
     * in memory of a halted device contains incomplete changes. They must neither be
     * used nor saved, so every access fails with a {@link DeviceHaltedException} and
     * the network is stopped. The database still contains the state before the
     * failed modification, which is loaded when the device is started again.
     */
    public Throwable haltedBy() {
        return haltedBy;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    private void checkNotHalted() {
        if (haltedBy != null)
            throw new DeviceHaltedException(haltedBy);
    }

    private void checkOpen() {
        if (closed)
            throw new IllegalStateException("The device has been closed");
        checkNotHalted();
    }

    /** See {@link #modify(Supplier)}. */
    public void modify(Runnable modification) {
        modify(() -> {
            modification.run();
            return null;
        });
    }

    // ------------------------------------------------------------------
    // Hosted profiles
    // ------------------------------------------------------------------

    /**
     * The access keys of those of the given profiles which are hosted by this device,
     * even if their PROFILE sync unit is not available yet.
     */
    public synchronized List<PrivKey> hostedAccessKeys(Collection<ProfileId> profileIds) {
        checkNotHalted();
        return profileIds.stream().filter(profileId -> findProfileIndex(profileId) >= 0)
                .map(profileId -> deviceState.accessKey(profileId)).toList();
    }

    /**
     * The PROFILE sync units which are available on this device, thus neither being
     * joined nor left.
     */
    public Stream<ProfileSyncUnit> profileSyncUnits() {
        return allProfileSyncUnits().filter(Device::isAvailable);
    }

    private Stream<ProfileSyncUnit> allProfileSyncUnits() {
        return deviceState.syncUnits.values().stream()
                .filter(ProfileSyncUnit.class::isInstance).map(ProfileSyncUnit.class::cast);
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
     * The PROFILE sync unit of a profile, or {@code null} if it is not available on this
     * device, also while it is being joined. Much faster than searching the profile
     * configurations, which derives the profile ids from the private keys.
     */
    public ProfileSyncUnit findProfileSyncUnit(ProfileId profileId) {
        ProfileSyncUnit unit = findAnyProfileSyncUnit(profileId);
        return unit == null || !isAvailable(unit) ? null : unit;
    }

    /**
     * Like {@link #findProfileSyncUnit(ProfileId)}, but {@code null} if nothing can be recorded
     * as this device has been removed, see {@link OperationBasedSyncUnit#isExcluded()}.
     */
    public ProfileSyncUnit findWritableProfileSyncUnit(ProfileId profileId) {
        ProfileSyncUnit unit = findProfileSyncUnit(profileId);
        return unit == null || unit.isExcluded() ? null : unit;
    }

    private static boolean isAvailable(OperationBasedSyncUnit<?> unit) {
        return !unit.isJoining() && !unit.hasLeft();
    }

    /**
     * Like {@link #findProfileSyncUnit(ProfileId)}, but also returns a unit which is
     * being joined, or which this device has left. Only used to synchronize it.
     */
    public ProfileSyncUnit findAnyProfileSyncUnit(ProfileId profileId) {
        return (ProfileSyncUnit) deviceState.syncUnits.get(ProfileSyncUnit.syncUnitId(profileId));
    }

    /** The version of the terms of use the user has accepted, 0 if none. */
    public int acceptedTerms() {
        return deviceState.deviceProfileConfigurations.getAcceptedTerms();
    }

    /** Has to be called within {@link #modify(Supplier)}. */
    public void setAcceptedTerms(int version) {
        updateProfileConfigurations(
                deviceState.deviceProfileConfigurations.toBuilder().setAcceptedTerms(version).build());
    }

    // ------------------------------------------------------------------
    // Folders
    // ------------------------------------------------------------------

    /** Which folders are downloaded. */
    public SharedFolderSettingsProto folderSettings() {
        return deviceState.deviceProfileConfigurations.getFolders();
    }

    /** Has to be called within {@link #modify(Supplier)}. */
    public void setFolderSettings(SharedFolderSettingsProto settings) {
        updateProfileConfigurations(deviceState.deviceProfileConfigurations.toBuilder().setFolders(settings).build());
    }

    /** The profiles of this device which have the folder in their list. */
    public Set<ProfileId> folderLocalProfiles(FullGuid id) {
        return deviceState.folderProfiles.localProfiles(id);
    }

    /** The profiles of this device which have the album in their list. */
    public Set<ProfileId> albumLocalProfiles(FullGuid id) {
        return deviceState.albumProfiles.localProfiles(id);
    }

    /** The folders and albums on this device no other profile of it takes part in. */
    public Stream<SharedSyncUnit<?>> sharedUnitsOnlyOf(ProfileId profile) {
        var only = Set.of(profile);
        return Stream.concat(allFolders().filter(unit -> folderLocalProfiles(unit.id).equals(only)),
                allAlbums().filter(unit -> albumLocalProfiles(unit.id).equals(only)));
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
     * profile.
     */
    public SharedFolderSyncUnit createFolder(ProfileId creator) {
        checkProfileExists(creator);
        return addFolder(SharedSyncUnit.newId(creator), false);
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
     * Removes the sync unit of a folder, including the files, or of a photo library,
     * and saves the device.
     *
     * @throws IllegalArgumentException if this device does not have the unit
     */
    public void removeUnit(FullGuid id) {
        modify(() -> {
            var unit = findAnyUnit(id);
            if (unit == null || unit instanceof ProfileSyncUnit)
                throw new IllegalArgumentException("Unknown folder or library " + id);
            removeUnitData(id);
        });
    }

    /**
     * Like {@link #removeUnit}, but has to be called within
     * {@link #modify(Supplier)}.
     */
    public void removeUnitData(FullGuid id) {
        deviceState.syncUnits.remove(id);
        deviceState.removedSyncUnits.add(id);
    }

    private SharedFolderSyncUnit addFolder(FullGuid id, boolean joining) {
        var unit = SharedFolderSyncUnit.create(storage, id, deviceState.folderProfiles, joining, name);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, unit);
        return unit;
    }

    // ------------------------------------------------------------------
    // Photos
    // ------------------------------------------------------------------

    /**
     * The photo library of a profile, or {@code null} if it is not available on this
     * device, also while it is being joined. It can be excluded, see
     * {@link OperationBasedSyncUnit#isExcluded()}.
     */
    public PhotoSyncUnit findLibrary(ProfileId profile) {
        var unit = findAnyLibrary(profile);
        return unit == null || !isAvailable(unit) ? null : unit;
    }

    /**
     * Like {@link #findLibrary}, but also returns a library which is being joined, or
     * which this device has left.
     */
    public PhotoSyncUnit findAnyLibrary(ProfileId profile) {
        return (PhotoSyncUnit) findAnyUnit(PhotoSyncUnit.libraryId(profile));
    }

    /**
     * Adds the library of a profile of this device. Has to be called within
     * {@link #modify(Supplier)}.
     *
     * @param joining whether it exists on other devices
     */
    public void addLibrary(ProfileId profile, boolean joining) {
        addLibrary(profile, deviceState.accessKey(profile), joining);
    }

    private void addLibrary(ProfileId profile, PrivKey accessKey, boolean joining) {
        var id = PhotoSyncUnit.libraryId(profile);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, PhotoSyncUnit.create(storage, profile, accessKey, joining, name));
    }

    /**
     * The sync units of the albums on this device, also those which are being joined or
     * which this device has left.
     */
    public Stream<PhotoSyncUnit> allAlbums() {
        return allPhotoUnits().filter(unit -> !unit.isLibrary());
    }

    /** All libraries, followed by all albums. */
    public Stream<PhotoSyncUnit> allPhotoUnits() {
        return deviceState.syncUnits.values().stream().filter(PhotoSyncUnit.class::isInstance)
                .map(PhotoSyncUnit.class::cast).sorted(Comparator.comparing(unit -> !unit.isLibrary()));
    }

    /** The operations on the shared folders or the albums. */
    public SharedUnitService<?> sharedUnits(SharedUnitType type) {
        return switch (type) {
            case FOLDER -> folders;
            case ALBUM -> albums;
        };
    }

    /** Like {@link #findLibrary}, for an album. */
    public PhotoSyncUnit findAlbum(FullGuid id) {
        return findAnyUnit(id) instanceof PhotoSyncUnit unit && !unit.isLibrary() && isAvailable(unit) ? unit : null;
    }

    /** Like {@link #createFolder}, for an album. */
    public PhotoSyncUnit createAlbum(ProfileId creator) {
        checkProfileExists(creator);
        return addAlbum(SharedSyncUnit.newId(creator), false);
    }

    /** Like {@link #joinFolder}, for an album. */
    public void joinAlbum(FullGuid id) {
        if (findAnyUnit(id) == null)
            addAlbum(id, true);
    }

    private PhotoSyncUnit addAlbum(FullGuid id, boolean joining) {
        var unit = PhotoSyncUnit.createAlbum(storage, id, deviceState.albumProfiles, joining, name);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, unit);
        return unit;
    }

    /**
     * The full files and previews of the photos. Access them within
     * {@link #read(Supplier)} or {@link #modify(Supplier)} only.
     */
    public PhotoContentStore photoContentStore() {
        return deviceState.photoContents;
    }

    /** Which photos were imported on this device. See {@link #photoContentStore()}. */
    public PhotoSourceStore photoSources() {
        return deviceState.photoSources;
    }

    /** The unused space of the database file in bytes, which is used before extending it. */
    public synchronized long unusedDatabaseBytes() {
        checkOpen();
        return storage.unusedBytes();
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
                checkNotHalted();
                key = deviceState.devicePrivateKey;
                // from now on, the threads of the network use the device as well
                storage.requireLock(this);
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
     * Whether the PROFILE sync unit of the given profile is available on this device. It
     * is available for a profile created on this device, but not for an imported profile
     * until the device has joined the sync unit.
     *
     * @throws IllegalArgumentException if this device has no such profile
     */
    public synchronized boolean hasProfileSyncUnit(ProfileId profileId) {
        if (findProfileSyncUnit(profileId) != null)
            return true;
        checkProfileExists(profileId);
        return false;
    }

    /**
     * The PROFILE sync unit of a profile of this device. Access it within
     * {@link #read(Supplier)} or {@link #modify(Supplier)} only.
     *
     * @throws IllegalArgumentException if this device has no such profile
     * @throws IllegalStateException    if the sync unit is not available, see
     *                                  {@link #hasProfileSyncUnit(ProfileId)}, or if it is
     *                                  modified although this device has been removed, see
     *                                  {@link #findWritableProfileSyncUnit}
     */
    public synchronized ProfileSyncUnit profileSyncUnit(ProfileId profileId) {
        ProfileSyncUnit unit = findProfileSyncUnit(profileId);
        if (unit == null) {
            checkProfileExists(profileId);
            throw new IllegalStateException("The data of profile " + profileId
                    + " is not available on this device yet: the device has not joined the profile's sync unit");
        }
        // fails before anything has been changed, which would halt the device
        if (modifying && unit.isExcluded())
            throw new IllegalStateException("Update the app on this device to use your profile");
        return unit;
    }

    /** Creates the PROFILE sync unit of a new profile of this device. */
    private void addProfileSyncUnit(ProfileId profileId, DeviceProfileConfigurationProto config, boolean joining) {
        var id = ProfileSyncUnit.syncUnitId(profileId);
        deviceState.removedSyncUnits.remove(id);
        deviceState.syncUnits.put(id, ProfileSyncUnit.create(storage, profileId,
                DeviceProfileConfigs.privateKey(config.getAccessKey()), joining, name));
    }

    private void updateProfileConfigurations(DeviceProfileConfigurationsProto configs) {
        deviceState.deviceProfileConfigurations = configs;
        deviceState.deviceProfileConfigurationsChanged = true;
        deviceState.localProfilesChanged();
    }

    /** @throws IllegalArgumentException if this device has no such profile */
    private void checkProfileExists(ProfileId profileId) {
        profileIndex(profileId);
    }

    private int profileIndex(ProfileId profileId) {
        int index = findProfileIndex(profileId);
        if (index < 0)
            throw new IllegalArgumentException("Unknown profile " + profileId);
        return index;
    }

    private int findProfileIndex(ProfileId profileId) {
        Objects.requireNonNull(profileId, "profileId");
        var configs = deviceState.deviceProfileConfigurations.getConfigsList();
        for (int i = 0; i < configs.size(); i++) {
            if (DeviceProfileConfigs.profileId(configs.get(i)).equals(profileId))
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
