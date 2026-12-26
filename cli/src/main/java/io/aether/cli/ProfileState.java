package io.aether.cli;

import io.aether.api.clienttypes.ClientStateForSave;
import io.aether.api.common.KeySignPublic;
import io.aether.api.common.KeySymmetric;
import io.aether.cloud.client.ClientStateInMemory;
import io.aether.net.fastMeta.MetaContext;
import io.aether.utils.dataio.DataInOut;
import io.aether.utils.dataio.DataInOutStatic;

import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;

final class ProfileState {
    static final String WEB = "aether-client-state-v1";
    static final String JAVA = "aether-client-state-java-v1";
    static final int LIMIT = 1024 * 1024;

    static ClientStateInMemory decode(byte[] bytes, String format, UUID uid, UUID parent) {
        if (bytes.length == 0 || bytes.length > LIMIT) throw new IllegalArgumentException();
        // The web DTO has no nullable fields. Java prefixes the DTO with a null mask.
        byte[] wire = bytes;
        if (WEB.equals(format)) {
            wire = new byte[bytes.length + 1];
            wire[0] = 1;
            System.arraycopy(bytes, 0, wire, 1, bytes.length);
        } else if (!JAVA.equals(format)) {
            throw new IllegalArgumentException();
        }
        try {
            var input = new DataInOutStatic(wire);
            var dto = ClientStateForSave.META.deserialize(MetaContext.STUB, input);
            var encoded = new DataInOut();
            ClientStateForSave.META.serialize(MetaContext.STUB, dto, encoded);
            if (input.getSizeForRead() != 0 || !Arrays.equals(encoded.toArray(), wire)
                    || !uid.equals(dto.getUid()) || !parent.equals(dto.getParentUid())
                    || dto.getAlias() == null || dto.getAlias().equals(new UUID(0, 0))
                    || !(dto.getMasterKey() instanceof KeySymmetric key)
                    || key.getData().length != 32 || dto.getRootSigners().length == 0
                    || dto.getServers().length == 0 || dto.getRegistrationUri().length == 0
                    || dto.getPeerIdentityCredentials() != null) {
                throw new IllegalArgumentException();
            }
            for (var signer : dto.getRootSigners()) {
                if (!(signer instanceof KeySignPublic)) throw new IllegalArgumentException();
            }
            var ids = new HashSet<Integer>();
            for (var server : dto.getServers()) {
                if (!ids.add((int) server.getId())) throw new IllegalArgumentException();
            }
            var users = new HashSet<UUID>();
            for (var user : dto.getClients()) {
                if (!users.add(user.getUid())) throw new IllegalArgumentException();
            }
            var state = new ClientStateInMemory(dto);
            var cloud = state.getCloud(uid);
            if (cloud == null || cloud.getData().length == 0 || state.getRootSigners().isEmpty()
                    || !io.aether.api.CryptoUtils.of(key).getProviderName().equalsIgnoreCase(
                            state.getCryptoLib().name())) throw new IllegalArgumentException();
            for (short sid : cloud.getData()) {
                if (!ids.contains((int) sid)) throw new IllegalArgumentException();
            }
            return state;
        } finally {
            if (wire != bytes) Arrays.fill(wire, (byte) 0);
        }
    }
}
