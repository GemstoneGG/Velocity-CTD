/*
 * Copyright (C) 2018-2023 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.connection.client;

import static com.google.common.net.UrlEscapers.urlFormParameterEscaper;
import static com.velocitypowered.proxy.VelocityServer.GENERAL_GSON;
import static com.velocitypowered.proxy.connection.VelocityConstants.EMPTY_BYTE_ARRAY;
import static com.velocitypowered.proxy.crypto.EncryptionUtils.decryptRsa;
import static com.velocitypowered.proxy.crypto.EncryptionUtils.generateServerId;

import com.google.common.base.Preconditions;
import com.google.common.primitives.Longs;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent.PreLoginComponentResult;
import com.velocitypowered.api.network.HandshakeIntent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.crypto.IdentifiedKey;
import com.velocitypowered.api.util.GameProfile;
import com.velocitypowered.proxy.VelocityServer;
import com.velocitypowered.proxy.config.VelocityConfiguration;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.connection.player.resourcepack.ResourcePackTransfer;
import com.velocitypowered.proxy.connection.util.FallbackServers;
import com.velocitypowered.proxy.crypto.IdentifiedKeyImpl;
import com.velocitypowered.proxy.crypto.SessionKeyExchange;
import com.velocitypowered.proxy.crypto.SessionKeyExchange.SessionKeys;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.netty.MinecraftDecoder;
import com.velocitypowered.proxy.protocol.packet.ClientboundApplyOptionsPacket;
import com.velocitypowered.proxy.protocol.packet.ClientboundCookieRequestPacket;
import com.velocitypowered.proxy.protocol.packet.ConnectionOptions;
import com.velocitypowered.proxy.protocol.packet.EncryptionRequestPacket;
import com.velocitypowered.proxy.protocol.packet.EncryptionResponsePacket;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginPacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundCookieResponsePacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundOptionsAppliedPacket;
import com.velocitypowered.proxy.util.VelocityProperties;
import io.netty.buffer.ByteBuf;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleRequestBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Handles authenticating the player to Mojang's servers.
 */
public class InitialLoginSessionHandler implements MinecraftSessionHandler {

  private static final Logger LOGGER = LogManager.getLogger(InitialLoginSessionHandler.class);

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  // the server id in the 26.4+ key packet, which is also side A's name in the key derivation
  // (vanilla uses "server")
  private static final String KEY_EXCHANGE_SERVER_ID = "server";

  private static final String MOJANG_HASJOINED_GET_PARAMS = "?username=%s&serverId=%s";

  private static final String MOJANG_HASJOINED_URL =
      System.getProperty("mojang.sessionserver",
              "https://sessionserver.mojang.com/session/minecraft/hasJoined")
          .concat(MOJANG_HASJOINED_GET_PARAMS);

  private final VelocityServer server;
  private final MinecraftConnection mcConnection;
  private final LoginInboundConnection inbound;
  private @MonotonicNonNull ServerLoginPacket login;
  private byte[] verify = EMPTY_BYTE_ARRAY;

  private boolean authenticateWithMojang;

  private LoginState currentState = LoginState.LOGIN_PACKET_EXPECTED;
  // 26.4+: X25519 key exchange; encryption waits until the client confirms ApplyOptions.
  private @Nullable KeyPair keyExchangePair;
  private long keyExchangeSalt;
  private @Nullable SessionKeys pendingSessionKeys;
  private @Nullable AuthSessionHandler pendingAuthSessionHandler;
  private final boolean forceKeyAuthentication;

  private CompletableFuture<byte[]> appliedResourcePacksFuture;
  private boolean appliedResourcePacksCookieRequested;

  InitialLoginSessionHandler(VelocityServer server, MinecraftConnection mcConnection,
                             LoginInboundConnection inbound) {
    this.server = Preconditions.checkNotNull(server, "server");
    this.mcConnection = Preconditions.checkNotNull(mcConnection, "mcConnection");
    this.inbound = Preconditions.checkNotNull(inbound, "inbound");
    this.forceKeyAuthentication = VelocityProperties.readBoolean(
        "auth.forceSecureProfiles", server.getConfiguration().isForceKeyAuthentication());
  }

  private String resolveHasJoinedUrl() {
    return FallbackServers.getForcedHostEntry(server.getConfiguration(), inbound)
        .map(VelocityConfiguration.ForcedHostEntry::getSessionServer)
        .map(baseUrl -> baseUrl.concat(MOJANG_HASJOINED_GET_PARAMS))
        .orElse(MOJANG_HASJOINED_URL);
  }

  @Override
  public void activated() {
    if (inbound.getHandshakeIntent() == HandshakeIntent.TRANSFER) {
      appliedResourcePacksFuture = new CompletableFuture<byte[]>().completeOnTimeout(null, 20, TimeUnit.SECONDS);
      appliedResourcePacksCookieRequested = true;
      mcConnection.write(new ClientboundCookieRequestPacket(ResourcePackTransfer.APPLIED_RESOURCE_PACKS_KEY));
    } else {
      appliedResourcePacksFuture = CompletableFuture.completedFuture(null);
    }
  }

  @Override
  public boolean handle(ServerLoginPacket packet) {
    if (!assertState(LoginState.LOGIN_PACKET_EXPECTED)) {
      return true;
    }
    this.currentState = LoginState.LOGIN_PACKET_RECEIVED;
    IdentifiedKey playerKey = packet.getPlayerKey();
    if (playerKey != null) {
      if (playerKey.hasExpired()) {
        inbound.disconnect(
            Component.translatable("multiplayer.disconnect.invalid_public_key_signature"));
        return true;
      }

      boolean isKeyValid;
      if (playerKey.getKeyRevision() == IdentifiedKey.Revision.LINKED_V2
          && playerKey instanceof final IdentifiedKeyImpl keyImpl) {
        isKeyValid = keyImpl.internalAddHolder(packet.getHolderUuid());
      } else {
        isKeyValid = playerKey.isSignatureValid();
      }

      if (!isKeyValid) {
        inbound.disconnect(Component.translatable("multiplayer.disconnect.invalid_public_key"));
        return true;
      }
    } else if (mcConnection.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_1_19)
        && forceKeyAuthentication
        && mcConnection.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_1_19_3)) {
      inbound.disconnect(Component.translatable("multiplayer.disconnect.missing_public_key"));
      return true;
    }
    inbound.setPlayerKey(playerKey);
    this.login = packet;

    final PreLoginEvent event = new PreLoginEvent(inbound, login.getUsername(), login.getHolderUuid());
    server.getEventManager().fire(event).thenRunAsync(() -> {
      if (mcConnection.isClosed()) {
        // The player was disconnected
        return;
      }

      PreLoginComponentResult result = event.getResult();
      Optional<Component> disconnectReason = result.getReasonComponent();
      if (disconnectReason.isPresent()) {
        // The component is guaranteed to be provided if the connection was denied.
        inbound.disconnect(disconnectReason.get());
        return;
      }

      inbound.loginEventFired(() -> {
        if (mcConnection.isClosed()) {
          // The player was disconnected
          return;
        }

        mcConnection.eventLoop().execute(() -> {
          boolean onlineAuth = !result.isForceOfflineMode()
              && (server.getConfiguration().isOnlineMode() || result.isOnlineModeAllowed());
          boolean offlineEncryption = !onlineAuth
              && server.getConfiguration().isOfflineModeEncryptionEnabled()
              && mcConnection.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_1_20_5);

          if (onlineAuth || offlineEncryption) {
            // Request encryption.
            this.authenticateWithMojang = onlineAuth;
            EncryptionRequestPacket request = generateEncryptionRequest(onlineAuth);
            if (mcConnection.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_26_4)) {
              this.verify = Arrays.copyOf(request.getVerifyToken(), 4);
            }
            mcConnection.write(request);
            this.currentState = LoginState.ENCRYPTION_REQUEST_SENT;
          } else {
            mcConnection.setActiveSessionHandler(StateRegistry.LOGIN,
                new AuthSessionHandler(server, inbound,
                    GameProfile.forOfflinePlayer(login.getUsername()), false, null, appliedResourcePacksFuture));
          }
        });
      });
    }, mcConnection.eventLoop()).exceptionally((ex) -> {
      LOGGER.error("Exception in pre-login stage", ex);
      return null;
    });

    return true;
  }

  @Override
  public boolean handle(LoginPluginResponsePacket packet) {
    if (!this.inbound.handleLoginPluginResponse(packet)) {
      // An answer to a query this connection was never sent. Dropping it silently would still
      // count as activity, letting a client that never logs in hold its connection open.
      mcConnection.close(true);
    }
    return true;
  }

  @Override
  public boolean handle(LoginAcknowledgedPacket packet) {
    // Acknowledges a login success, which is only sent once authentication has finished.
    mcConnection.close(true);
    return true;
  }

  @Override
  public boolean handle(EncryptionResponsePacket packet) {
    if (!assertState(LoginState.ENCRYPTION_REQUEST_SENT)) {
      return true;
    }
    this.currentState = LoginState.ENCRYPTION_RESPONSE_RECEIVED;
    ServerLoginPacket login = this.login;
    if (login == null) {
      throw new IllegalStateException("No ServerLogin packet received yet.");
    }

    try {
      final String serverId;
      if (mcConnection.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_26_4)) {
        serverId = handleKeyExchange(packet, login);
      } else {
        serverId = handleRsaEncryptionResponse(packet);
      }

      if (!authenticateWithMojang) {
        startAuthSession(new AuthSessionHandler(server, inbound,
            GameProfile.forOfflinePlayer(login.getUsername()), false, null, appliedResourcePacksFuture));
        return true;
      }

      String playerIp = ((InetSocketAddress) mcConnection.getRemoteAddress()).getHostString();
      String url = String.format(resolveHasJoinedUrl(), urlFormParameterEscaper().escape(login.getUsername()), serverId);

      if (server.getConfiguration().shouldPreventClientProxyConnections()) {
        url += "&ip=" + urlFormParameterEscaper().escape(playerIp);
      }

      SimpleHttpRequest httpRequest = SimpleRequestBuilder.get(url).build();

      server.getConnectionManager().sendAsync(httpRequest)
          .whenCompleteAsync((response, throwable) -> {
            if (mcConnection.isClosed()) {
              // The player disconnected after we authenticated them.
              return;
            }

            if (throwable != null) {
              LOGGER.error("Unable to authenticate player", throwable);
              inbound.disconnect(Component.translatable("multiplayer.disconnect.authservers_down"));
              return;
            }

            if (response.getCode() == 200) {
              GameProfile profile = GENERAL_GSON.fromJson(response.getBodyText(), GameProfile.class);

              // Not so fast, now we verify the public key for 1.19.1+
              if (inbound.getIdentifiedKey() != null
                  && inbound.getIdentifiedKey().getKeyRevision() == IdentifiedKey.Revision.LINKED_V2
                  && inbound.getIdentifiedKey() instanceof final IdentifiedKeyImpl key) {
                if (!key.internalAddHolder(profile.getId())) {
                  inbound.disconnect(
                      Component.translatable("multiplayer.disconnect.invalid_public_key"));
                }
              }
              // All went well, initialize the session.
              startAuthSession(
                  new AuthSessionHandler(server, inbound, profile, true, serverId, appliedResourcePacksFuture));
            } else if (response.getCode() == 204) {
              // Apparently, an offline-mode user logged onto this online-mode proxy.
              inbound.disconnect(
                  Component.translatable("velocity.error.online-mode-only", NamedTextColor.RED));
            } else {
              // Something else went wrong
              LOGGER.error(
                  "Got an unexpected error code {} whilst contacting Mojang to log in {} ({})",
                  response.getCode(), login.getUsername(), playerIp);
              inbound.disconnect(Component.translatable("multiplayer.disconnect.authservers_down"));
            }
          }, mcConnection.eventLoop());
    } catch (GeneralSecurityException e) {
      LOGGER.error("Unable to enable encryption", e);
      mcConnection.close(true);
    }
    return true;
  }

  @Override
  public boolean handle(ServerboundCookieResponsePacket packet) {
    if (appliedResourcePacksCookieRequested
        && packet.getKey().equals(ResourcePackTransfer.APPLIED_RESOURCE_PACKS_KEY)) {
      appliedResourcePacksCookieRequested = false;
      appliedResourcePacksFuture.complete(packet.getPayload());
      return true;
    }

    // The only cookie requested here is the applied resource packs one, once, for a transfer.
    mcConnection.close(true);
    return true;
  }

  @Override
  public boolean handle(ServerboundOptionsAppliedPacket packet) {
    if (!assertState(LoginState.APPLY_OPTIONS_SENT)) {
      return true;
    }
    SessionKeys sessionKeys = pendingSessionKeys;
    AuthSessionHandler authSessionHandler = pendingAuthSessionHandler;
    if (mcConnection.isClosed() || sessionKeys == null || authSessionHandler == null) {
      return true;
    }
    this.currentState = LoginState.OPTIONS_APPLIED;
    this.pendingSessionKeys = null;
    this.pendingAuthSessionHandler = null;

    try {
      // OptionsApplied was the client's last plaintext packet. The client sends nothing else
      // until we answer, so no encrypted bytes can be buffered behind it yet.
      mcConnection.enableEncryption(sessionKeys);
    } catch (GeneralSecurityException e) {
      LOGGER.error("Unable to enable encryption", e);
      mcConnection.close(true);
      return true;
    }
    mcConnection.setActiveSessionHandler(StateRegistry.LOGIN, authSessionHandler);
    return true;
  }

  /**
   * Switches to the given {@link AuthSessionHandler}. For 26.4+ clients, encryption is only
   * enabled once the client confirms ApplyOptions, so the switch is deferred until then.
   */
  private void startAuthSession(AuthSessionHandler authSessionHandler) {
    if (pendingSessionKeys != null) {
      // 26.4+: ask the client to switch encryption on and wait for its confirmation.
      pendingAuthSessionHandler = authSessionHandler;
      currentState = LoginState.APPLY_OPTIONS_SENT;
      mcConnection.write(new ClientboundApplyOptionsPacket(ConnectionOptions.ENCRYPTION));
    } else {
      mcConnection.setActiveSessionHandler(StateRegistry.LOGIN, authSessionHandler);
    }
  }

  private String handleRsaEncryptionResponse(EncryptionResponsePacket packet)
      throws GeneralSecurityException {
    if (verify.length == 0) {
      throw new IllegalStateException("No EncryptionRequest packet sent yet.");
    }

    KeyPair serverKeyPair = server.getServerKeyPair();
    if (inbound.getIdentifiedKey() != null) {
      IdentifiedKey playerKey = inbound.getIdentifiedKey();
      if (!playerKey.verifyDataSignature(packet.getVerifyToken(), verify,
          Longs.toByteArray(packet.getSalt()))) {
        throw new IllegalStateException("Invalid client public signature.");
      }
    } else {
      byte[] decryptedVerifyToken = decryptRsa(serverKeyPair, packet.getVerifyToken());
      if (!MessageDigest.isEqual(verify, decryptedVerifyToken)) {
        throw new IllegalStateException("Unable to successfully decrypt the verification token.");
      }
    }

    byte[] decryptedSharedSecret = decryptRsa(serverKeyPair, packet.getSharedSecret());

    // Go ahead and enable encryption. Once the client sends EncryptionResponse, encryption
    // is enabled.
    mcConnection.enableEncryption(decryptedSharedSecret);
    return generateServerId(decryptedSharedSecret, serverKeyPair.getPublic());
  }

  // 26.4+: derive the session keys, check the client's signature over the key exchange and keep
  // the keys until the client has confirmed ApplyOptions.
  private String handleKeyExchange(EncryptionResponsePacket packet, ServerLoginPacket login)
      throws GeneralSecurityException {
    KeyPair keyPair = this.keyExchangePair;
    if (keyPair == null) {
      throw new IllegalStateException("No EncryptionRequest packet sent yet.");
    }
    this.keyExchangePair = null;

    SessionKeys keys = SessionKeyExchange.deriveServerSide(keyPair, KEY_EXCHANGE_SERVER_ID,
        SessionKeyExchange.parsePublicKey(packet.getPublicKey()), login.getUsername(),
        mcConnection.getProtocolVersion().getProtocol(), keyExchangeSalt, authenticateWithMojang);
    if (!MessageDigest.isEqual(keys.integrityDigest(), packet.getSignature())) {
      throw new IllegalStateException("Invalid key exchange signature.");
    }
    this.pendingSessionKeys = keys;
    return keys.serverId();
  }

  private EncryptionRequestPacket generateEncryptionRequest(boolean shouldAuthenticate) {
    if (mcConnection.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_26_4)) {
      KeyPair keyPair = SessionKeyExchange.generateKeyPair(SECURE_RANDOM);
      this.keyExchangePair = keyPair;
      this.keyExchangeSalt = SECURE_RANDOM.nextLong();

      EncryptionRequestPacket request = new EncryptionRequestPacket();
      request.setServerId(KEY_EXCHANGE_SERVER_ID);
      request.setPublicKey(keyPair.getPublic().getEncoded());
      request.setSalt(keyExchangeSalt);
      request.setShouldAuthenticate(shouldAuthenticate);
      return request;
    }

    byte[] verify = new byte[4];
    SECURE_RANDOM.nextBytes(verify);

    EncryptionRequestPacket request = new EncryptionRequestPacket();
    request.setPublicKey(server.getServerKeyPair().getPublic().getEncoded());
    request.setVerifyToken(verify);
    request.setShouldAuthenticate(shouldAuthenticate);
    return request;
  }

  @Override
  public void handleUnknown(ByteBuf buf) {
    mcConnection.close(true);
  }

  @Override
  public void disconnected() {
    this.inbound.cleanup();
  }

  private boolean assertState(LoginState expectedState) {
    if (this.currentState != expectedState) {
      if (MinecraftDecoder.DEBUG) {
        LOGGER.error("{} Received an unexpected packet requiring state {}, but we are in {}",
            inbound,
            expectedState, this.currentState);
      }
      mcConnection.close(true);
      return false;
    }
    return true;
  }

  private enum LoginState {
    LOGIN_PACKET_EXPECTED,
    LOGIN_PACKET_RECEIVED,
    ENCRYPTION_REQUEST_SENT,
    ENCRYPTION_RESPONSE_RECEIVED,
    APPLY_OPTIONS_SENT, // 26.4+
    OPTIONS_APPLIED // 26.4+
  }
}
