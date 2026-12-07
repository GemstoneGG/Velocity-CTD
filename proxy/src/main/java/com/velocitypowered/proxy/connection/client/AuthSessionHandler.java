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

import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_8;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_4;

import com.google.common.base.Preconditions;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.event.player.CookieReceiveEvent;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.event.player.PlayerChooseInitialServerEvent;
import com.velocitypowered.api.network.HandshakeIntent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.proxy.crypto.IdentifiedKey;
import com.velocitypowered.api.proxy.server.PlayerInfoForwarding;
import com.velocitypowered.api.util.GameProfile;
import com.velocitypowered.api.util.UuidUtils;
import com.velocitypowered.proxy.VelocityServer;
import com.velocitypowered.proxy.config.VelocityConfiguration;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.connection.player.resourcepack.ResourcePackTransfer;
import com.velocitypowered.proxy.crypto.IdentifiedKeyImpl;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.packet.ConnectionOptions;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundCookieResponsePacket;
import com.velocitypowered.proxy.protocol.packet.SetCompressionPacket;
import com.velocitypowered.proxy.server.VelocityRegisteredServer;
import io.netty.buffer.ByteBuf;
import java.security.SignatureException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.message.ParameterizedMessageFactory;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;

/**
 * A session handler that is activated to complete the login phase.
 */
public class AuthSessionHandler implements MinecraftSessionHandler {

  private static final Logger LOGGER = LogManager.getLogger(AuthSessionHandler.class, new ParameterizedMessageFactory());

  /**
   * Logger for Adventure components.
   */
  private static final ComponentLogger COMPONENT_LOGGER = ComponentLogger.logger(AuthSessionHandler.class);

  private final VelocityServer server;
  private final MinecraftConnection mcConnection;
  private final LoginInboundConnection inbound;
  private GameProfile profile;
  private @MonotonicNonNull ConnectedPlayer connectedPlayer;
  private final boolean onlineMode;
  private State loginState = State.START; // 1.20.2+
  private final String serverIdHash;
  // 26.4+: SetCompression only announces the threshold; the client switches compression on
  // once LoginSuccess (with the compression option) is acknowledged.
  private int pendingCompressionThreshold = -1;

  private final CompletableFuture<byte[]> appliedResourcePacksFuture;

  /**
   * The minimum Minecraft version allowed to connect.
   */
  private final String minimumVersion;

  /**
   * The maximum Minecraft version allowed to connect.
   */
  private final String maximumVersion;

  AuthSessionHandler(VelocityServer server, LoginInboundConnection inbound,
                     GameProfile profile, boolean onlineMode, String serverIdHash,
                     CompletableFuture<byte[]> appliedResourcePacksFuture) {
    this.server = Preconditions.checkNotNull(server, "server");
    this.inbound = Preconditions.checkNotNull(inbound, "inbound");
    this.profile = Preconditions.checkNotNull(profile, "profile");
    this.onlineMode = onlineMode;
    this.mcConnection = inbound.delegatedConnection();
    this.serverIdHash = serverIdHash;
    this.appliedResourcePacksFuture = appliedResourcePacksFuture;
    this.minimumVersion = server.getConfiguration().getMinimumVersion();
    this.maximumVersion = server.getConfiguration().getMaximumVersion()
        .orElse(ProtocolVersion.MAXIMUM_VERSION.getMostRecentSupportedVersion());
  }

  @Override
  public void activated() {
    // Some connection types may need to alter the game profile.
    profile = mcConnection.getType().addGameProfileTokensIfRequired(profile, server.getConfiguration().getPlayerInfoForwardingMode());
    GameProfileRequestEvent profileRequestEvent = new GameProfileRequestEvent(inbound, profile, onlineMode);
    GameProfile finalProfile = profile;

    // Make sure the player is on the minimum version set in configuration or higher
    if (!versionCheck(mcConnection)) {
      if (server.getConfiguration().isLogOfflineConnections() || (!server.getConfiguration().isLogMinimumVersion())) {
        return;
      }

      String discMessage = String.format("[initial connection] %s (%s) has disconnected: ",
          finalProfile.getName(),
          mcConnection.getRemoteAddress().toString());

      COMPONENT_LOGGER.info(Component.text(discMessage).append(
          Component.translatable("velocity.error.modern-forwarding-needs-new-client", NamedTextColor.RED)
              .arguments(
                  Argument.string("min", minimumVersion),
                  Argument.string("max", maximumVersion))));
      return;
    }

    server.getEventManager().fire(profileRequestEvent).thenComposeAsync(profileEvent -> {
      if (mcConnection.isClosed()) {
        // The player disconnected after we authenticated them.
        return CompletableFuture.completedFuture(null);
      }

      GameProfile resolvedProfile = profileEvent.getGameProfile();

      // Initiate a regular connection and move over to it. Duplicate-detection and IP-check
      // rejection happen atomically inside server.registerConnection() under the identity
      // lock; if rejected, the !registered branch below disconnects the player. Because
      // LoginEvent never fires for a rejected player, the natural teardown path does not
      // fire a spurious DisconnectEvent (see PlayerRegistry#fireDisconnectAndCleanup).
      ConnectedPlayer player = new ConnectedPlayer(server, resolvedProfile,
          mcConnection, inbound.getVirtualHost().orElse(null), inbound.getRawVirtualHost().orElse(null), onlineMode,
          inbound.getHandshakeIntent(), inbound.getIdentifiedKey());
      this.connectedPlayer = player;

      return server.registerConnection(player).thenComposeAsync(registered -> {
        if (!registered && mcConnection.isClosed()) {
          // Closed while waiting for the identity lock, so it is not connected anywhere else.
          return CompletableFuture.completedFuture(null);
        }
        if (!registered) {
          player.disconnect0(
              Component.translatable("velocity.error.already-connected-proxy", NamedTextColor.RED),
              true);
          return CompletableFuture.completedFuture(null);
        }

        if (server.getConfiguration().isLogPlayerConnections()) {
          LOGGER.info("{} has connected", player);
        }

        return server.getEventManager()
            .fire(new PermissionsSetupEvent(player, ConnectedPlayer.DEFAULT_PERMISSIONS))
            .thenAcceptBothAsync(appliedResourcePacksFuture, (event, appliedResourcePacksCookie) -> {
              if (!mcConnection.isClosed()) {
                // wait for permissions to load, then set the players permission function
                PermissionFunction function = event.createFunction(player);
                if (function == null) {
                  LOGGER.error("A plugin permission provider {} provided an invalid permission "
                          + "function for player {}. This is a bug in the plugin, not in "
                          + "Velocity. Falling back to the default permission function.",
                      event.getProvider().getClass().getName(), player.getUsername());
                } else {
                  player.setPermissionFunction(function);
                }
                loadAppliedResourcePacks(player, appliedResourcePacksCookie);
                startLoginCompletion(player);
              }
            }, mcConnection.eventLoop());
      }, mcConnection.eventLoop());
    }, mcConnection.eventLoop()).exceptionally((ex) -> {
      LOGGER.error("Exception during connection of {}", finalProfile, ex);
      return null;
    });
  }

  private void loadAppliedResourcePacks(ConnectedPlayer player, byte[] cookieData) {
    if (player.getHandshakeIntent() != HandshakeIntent.TRANSFER || cookieData == null) {
      return;
    }

    try {
      ResourcePackTransfer.TransferSession session = ResourcePackTransfer.decodeAndValidateCookieData(
          server.getTransferPackSecret().get(), cookieData);
      player.resourcePackHandler().loadAppliedResourcePacks(session.appliedPacks());
    } catch (SignatureException e) {
      LOGGER.warn("Signature error while loading applied resource packs of {}", player.getUsername(), e);
    } catch (RuntimeException e) {
      // Restoring pack state is best-effort; don't let exceptions bubble up and skip login completion.
      LOGGER.warn("Error while decoding applied resource packs of {}", player.getUsername(), e);
    }
  }

  private boolean versionCheck(MinecraftConnection connection) {
    ProtocolVersion minimumProtocolVersion = ProtocolVersion.getVersionByName(minimumVersion);
    ProtocolVersion maximumProtocolVersion = ProtocolVersion.getVersionByName(maximumVersion);
    String clientProtocolVersion = connection.getProtocolVersion().getVersionIntroducedIn();

    // Compare the client's protocol version with the minimum and maximum required versions
    if (ProtocolVersion.getVersionByName(clientProtocolVersion).lessThan(minimumProtocolVersion)
        || ProtocolVersion.getVersionByName(clientProtocolVersion).greaterThan(maximumProtocolVersion)) {
      this.inbound.disconnect(Component.translatable("velocity.error.modern-forwarding-needs-new-client", NamedTextColor.RED)
          .arguments(
              Argument.string("min", minimumVersion),
              Argument.string("max", maximumVersion)));
      return false;
    }

    return true;
  }

  private void startLoginCompletion(ConnectedPlayer player) {
    int threshold = server.getConfiguration().getCompressionThreshold();
    if (threshold >= 0 && mcConnection.getProtocolVersion().noLessThan(MINECRAFT_1_8)) {
      mcConnection.write(new SetCompressionPacket(threshold));
      if (mcConnection.getProtocolVersion().noLessThan(MINECRAFT_26_4)) {
        pendingCompressionThreshold = threshold;
      } else {
        mcConnection.setCompressionThreshold(threshold);
      }
    }
    VelocityConfiguration configuration = server.getConfiguration();
    UUID playerUniqueId = player.getUniqueId();
    if (configuration.getPlayerInfoForwardingMode() == PlayerInfoForwarding.NONE) {
      playerUniqueId = UuidUtils.generateOfflinePlayerUuid(player.getUsername());
    }

    if (player.getIdentifiedKey() != null) {
      final IdentifiedKey playerKey = player.getIdentifiedKey();
      if (playerKey.getSignatureHolder() == null) {
        if (playerKey instanceof IdentifiedKeyImpl unlinkedKey) {
          // Failsafe
          if (!unlinkedKey.internalAddHolder(player.getUniqueId())) {
            if (onlineMode) {
              inbound.disconnect(
                  Component.translatable("multiplayer.disconnect.invalid_public_key"));
              return;
            } else {
              LOGGER.warn("Key for player {} could not be verified!", player.getUsername());
            }
          }
        } else {
          LOGGER.warn("A custom key type has been set for player {}", player.getUsername());
        }
      } else {
        if (!Objects.equals(playerKey.getSignatureHolder(), playerUniqueId)) {
          LOGGER.warn("UUID for Player {} mismatches! "
              + "Chat/Commands signatures will not work correctly for this player!",
                  player.getUsername());
        }
      }
    }

    completeLoginProtocolPhaseAndInitialize(player);
  }

  @Override
  public boolean handle(LoginAcknowledgedPacket packet) {
    if (loginState != State.SUCCESS_SENT) {
      inbound.disconnect(Component.translatable("multiplayer.disconnect.invalid_player_data"));
    } else {
      loginState = State.ACKNOWLEDGED;
      if (pendingCompressionThreshold >= 0) {
        // LoginAcknowledged was the last uncompressed packet in both directions. We are still
        // inside the frame decoder's read loop, so the next frame already goes through the
        // decompressor.
        mcConnection.setCompressionThreshold(pendingCompressionThreshold);
      }
      mcConnection.setActiveSessionHandler(StateRegistry.CONFIG, new ClientConfigSessionHandler(server, connectedPlayer));

      ConnectedPlayer player = connectedPlayer;
      server.getEventManager().fire(new PostLoginEvent(player))
          .whenComplete((ignored, throwable) -> server.getPlayerRegistry().finalizeLogin(player))
          .thenCompose(ignored -> connectToInitialServer(player))
          .exceptionally((ex) -> {
            LOGGER.error("Exception while connecting {} to initial server", player, ex);
            return null;
          });
    }
    return true;
  }

  @Override
  public boolean handle(ServerboundCookieResponsePacket packet) {
    if (packet.getKey().equals(ResourcePackTransfer.APPLIED_RESOURCE_PACKS_KEY)) {
      appliedResourcePacksFuture.complete(packet.getPayload());
      return true;
    }

    server.getEventManager()
        .fire(new CookieReceiveEvent(connectedPlayer, packet.getKey(), packet.getPayload()))
        .thenAcceptAsync(event -> {
          if (event.getResult().isAllowed()) {
            // The received cookie must have been requested by a proxy plugin in login phase,
            // because if a backend server requests a cookie in login phase, the client is already
            // in config phase. Therefore, the only way, we receive a CookieResponsePacket from a
            // client in login phase is when a proxy plugin requested a cookie in login phase.
            throw new IllegalStateException(
                "A cookie was requested by a proxy plugin in login phase but the response wasn't handled");
          }
        }, mcConnection.eventLoop());

    return true;
  }

  private void completeLoginProtocolPhaseAndInitialize(ConnectedPlayer player) {
    mcConnection.setAssociation(player);

    player.markLoginEventFired();
    server.getEventManager().fire(new LoginEvent(player, serverIdHash)).thenAcceptAsync(event -> {
      if (mcConnection.isClosed()) {
        // The player was disconnected during LoginEvent processing. The natural teardown path
        // is in flight (or will be) and will fire DisconnectEvent + release the identity lock.
        return;
      }

      Optional<Component> reason = event.getResult().getReasonComponent();
      if (reason.isPresent()) {
        player.disconnect0(reason.get(), true);
      } else {
        // The cluster may query Redis, so don't wait for it on the event loop.
        this.server.getClusterPlayerService().onPlayerConnectAsync(player).thenAcceptAsync(allowed -> {
          if (!allowed) {
            return;
          }

          if (mcConnection.isClosed()) {
            // Teardown skipped the cluster since the player wasn't registered yet.
            this.server.getClusterPlayerService().onPlayerLoginAborted(player);
            return;
          }

          this.sendLoginSuccess(player);
        }, mcConnection.eventLoop()).exceptionally((ex) -> {
          LOGGER.error("Exception while completing the login of {}", player, ex);
          // Otherwise the client waits on the login screen until the login timeout.
          player.disconnect(Component.translatable("velocity.error.player-connection-error",
              NamedTextColor.RED));
          return null;
        });
      }
    }, mcConnection.eventLoop()).exceptionally((ex) -> {
      LOGGER.error("Exception while completing login initialisation phase for {}", player, ex);
      return null;
    });
  }

  private void sendLoginSuccess(ConnectedPlayer player) {
    player.fullyConnected();

    ServerLoginSuccessPacket success = new ServerLoginSuccessPacket();
    success.setUsername(player.getUsername());
    success.setProperties(player.getGameProfileProperties());
    success.setUuid(player.getUniqueId());
    if (inbound.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_26_2)) {
      success.setSessionId(server.getSessionId());
    }
    if (pendingCompressionThreshold >= 0) {
      success.setOptions(ConnectionOptions.COMPRESSION);
    }
    mcConnection.write(success);

    loginState = State.SUCCESS_SENT;
    if (inbound.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_1_20_2)) {
      loginState = State.ACKNOWLEDGED;
      mcConnection.setActiveSessionHandler(StateRegistry.PLAY, new InitialConnectSessionHandler(player, server));
      server.getEventManager().fire(new PostLoginEvent(player))
          .whenComplete((ignored, throwable) -> server.getPlayerRegistry().finalizeLogin(player))
          .thenCompose((ignored) -> connectToInitialServer(player))
          .exceptionally((ex) -> {
            LOGGER.error("Exception while connecting {} to initial server", player, ex);
            return null;
          });
    }
  }

  private CompletableFuture<Void> connectToInitialServer(ConnectedPlayer player) {
    Optional<VelocityRegisteredServer> initialFromConfig = player.currentServerRetrySession().getNextServerToTry();
    PlayerChooseInitialServerEvent event =
        new PlayerChooseInitialServerEvent(player, initialFromConfig.orElse(null));

    return server.getEventManager().fire(event).thenRunAsync(() -> {
      // Cast required (API event class)
      VelocityRegisteredServer toTry = (VelocityRegisteredServer) event.getInitialServer().orElse(null);
      if (toTry == null) {
        if (event.getReason().isPresent()) {
          player.disconnect0(event.getReason().get(), true);
        } else {
          player.disconnect0(
              Component.translatable("velocity.error.no-available-servers", NamedTextColor.RED), true);
        }

        return;
      }
      player.createConnectionRequest(toTry).fireAndForget();
    }, mcConnection.eventLoop());
  }

  @Override
  public void handleUnknown(ByteBuf buf) {
    mcConnection.close(true);
  }

  @Override
  public void disconnected() {
    if (connectedPlayer != null) {
      connectedPlayer.teardown();
    }
    this.inbound.cleanup();
  }

  enum State {
    START, SUCCESS_SENT, ACKNOWLEDGED
  }
}
