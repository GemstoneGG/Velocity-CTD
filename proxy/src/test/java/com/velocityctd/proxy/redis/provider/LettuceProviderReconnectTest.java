/*
 * Copyright (C) 2026 Velocity-CTD Contributors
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

package com.velocityctd.proxy.redis.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.velocityctd.proxy.redis.data.VelocitySudo;
import com.velocityctd.proxy.redis.handler.RouteHandler;
import com.velocityctd.proxy.redis.packet.DataPacket;
import com.velocityctd.proxy.redis.packet.PacketSerializer;
import com.velocitypowered.api.scheduler.Scheduler;
import com.velocitypowered.proxy.config.VelocityConfiguration;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.EpollProvider;
import io.lettuce.core.resource.IOUringProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LettuceProviderReconnectTest {

  private final PacketSerializer serializer = new PacketSerializer();
  private final List<String> handled = new ArrayList<>();
  private LettuceProvider provider;

  @BeforeEach
  void setUp() {
    VelocityConfiguration.Redis config = mock(VelocityConfiguration.Redis.class);
    when(config.getHost()).thenReturn("127.0.0.1");
    when(config.getPort()).thenReturn(6379);

    provider = new LettuceProvider(config, mock(Scheduler.class), serializer);
    provider.registerRoute(RouteHandler.consumer(VelocitySudo.class, data -> handled.add(data.message())));
  }

  private String packet(String message) {
    return serializer.serialize(DataPacket.of(new VelocitySudo(UUID.randomUUID(), message), serializer));
  }

  @Test
  void userTimeoutIsSetOnlyWhereSupported() {
    SocketOptions options = LettuceProvider.createClientOptions().getSocketOptions();

    assertEquals(EpollProvider.isAvailable() || IOUringProvider.isAvailable(),
        options.isEnableTcpUserTimeout());
    if (options.isEnableTcpUserTimeout()) {
      assertEquals(LettuceProvider.TCP_USER_TIMEOUT, options.getTcpUserTimeout().getTcpUserTimeout());
    }
  }

  @Test
  void userTimeoutIsShorterThanCommandTimeout() {
    assertTrue(LettuceProvider.TCP_USER_TIMEOUT.compareTo(RedisURI.DEFAULT_TIMEOUT_DURATION) < 0);
  }

  @Test
  void resentPacketIsHandledOnce() {
    String packet = packet("/first");

    provider.handleMessage(packet);
    provider.handleMessage(packet);

    assertEquals(List.of("/first"), handled);
  }

  @Test
  void equalPayloadsInDifferentPacketsAreAllHandled() {
    provider.handleMessage(packet("/same"));
    provider.handleMessage(packet("/same"));

    assertEquals(List.of("/same", "/same"), handled);
  }
}
