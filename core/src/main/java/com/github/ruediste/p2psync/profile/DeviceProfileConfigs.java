package com.github.ruediste.p2psync.profile;

import java.util.Arrays;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.Marshaling;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.PrivateKeyProto;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Conversion and validation helpers for {@link DeviceProfileConfigurationProto}.
 *
 * <p>
 * A {@link KeyPairProto} stores the key type together with the raw private key
 * material ({@link PrivKey#raw()}, the 32-byte seed for Ed25519) and the raw
 * public key ({@link PubKey#raw()}).
 */
public final class DeviceProfileConfigs {

    private DeviceProfileConfigs() {
    }

    /** Creates a configuration with a newly generated Ed25519 access key. */
    public static DeviceProfileConfigurationProto generate(String profileName) {
        return DeviceProfileConfigurationProto.newBuilder()
                .setAccessKey(toProto(PrivKey.generate(KeyType.ED25519)))
                .setProfileName(profileName)
                .build();
    }

    public static KeyPairProto toProto(PrivKey privateKey) {
        return KeyPairProto.newBuilder()
                .setType(privateKey.getKeyType())
                .setPrivateKey(ByteString.copyFrom(privateKey.raw()))
                .setPublicKey(ByteString.copyFrom(privateKey.publicKey().raw()))
                .build();
    }

    /**
     * Reconstructs the private key of a key pair.
     *
     * @throws IllegalArgumentException if the key pair is malformed or its public
     *                                  key does not belong to its private key
     */
    public static PrivKey privateKey(KeyPairProto keyPair) {
        PrivKey privateKey = Marshaling.unmarshalPrivateKey(PrivateKeyProto.newBuilder()
                .setType(keyPair.getType())
                .setData(keyPair.getPrivateKey())
                .build()
                .toByteArray());
        if (!Arrays.equals(privateKey.publicKey().raw(), keyPair.getPublicKey().toByteArray()))
            throw new IllegalArgumentException("The public key does not match the private key");
        return privateKey;
    }

    public static PubKey publicKey(DeviceProfileConfigurationProto config) {
        return privateKey(config.getAccessKey()).publicKey();
    }

    public static ProfileId profileId(DeviceProfileConfigurationProto config) {
        return ProfileId.fromPublicKey(publicKey(config));
    }

    /** Serializes a configuration (access key and profile name) for export. */
    public static byte[] serialize(DeviceProfileConfigurationProto config) {
        return config.toByteArray();
    }

    /**
     * Parses and validates an exported configuration.
     *
     * @throws IllegalArgumentException if the data is not a valid exported profile
     *                                  configuration
     */
    public static DeviceProfileConfigurationProto parse(byte[] data) {
        DeviceProfileConfigurationProto config;
        try {
            config = DeviceProfileConfigurationProto.parseFrom(data);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Not an exported access key", e);
        }
        if (!config.hasAccessKey())
            throw new IllegalArgumentException("The data does not contain an access key");
        privateKey(config.getAccessKey());
        return config;
    }
}
