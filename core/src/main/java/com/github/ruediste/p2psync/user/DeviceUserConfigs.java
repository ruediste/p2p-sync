package com.github.ruediste.p2psync.user;

import java.util.Arrays;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.Marshaling;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.PrivateKeyProto;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Conversion and validation helpers for {@link DeviceUserConfigurationProto}.
 *
 * <p>
 * A {@link KeyPairProto} stores the key type together with the raw private key
 * material ({@link PrivKey#raw()}, the 32-byte seed for Ed25519) and the raw
 * public key ({@link PubKey#raw()}).
 */
public final class DeviceUserConfigs {

    private DeviceUserConfigs() {
    }

    /** Creates a configuration with a newly generated Ed25519 user key pair. */
    public static DeviceUserConfigurationProto generate(String userLabel) {
        return DeviceUserConfigurationProto.newBuilder()
                .setKeyPair(toProto(PrivKey.generate(KeyType.ED25519)))
                .setUserLabel(userLabel)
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

    public static PubKey publicKey(DeviceUserConfigurationProto config) {
        return privateKey(config.getKeyPair()).publicKey();
    }

    public static UserId userId(DeviceUserConfigurationProto config) {
        return UserId.fromPublicKey(publicKey(config));
    }

    /** Serializes a configuration (key pair and user label) for export. */
    public static byte[] serialize(DeviceUserConfigurationProto config) {
        return config.toByteArray();
    }

    /**
     * Parses and validates an exported configuration.
     *
     * @throws IllegalArgumentException if the data is not a valid exported user
     *                                  configuration
     */
    public static DeviceUserConfigurationProto parse(byte[] data) {
        DeviceUserConfigurationProto config;
        try {
            config = DeviceUserConfigurationProto.parseFrom(data);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Not an exported user key pair", e);
        }
        if (!config.hasKeyPair())
            throw new IllegalArgumentException("The data does not contain a key pair");
        privateKey(config.getKeyPair());
        return config;
    }
}
