/*
 * This file is part of Velocitab, licensed under the Apache License 2.0.
 *
 *  Copyright (c) William278 <will27528@gmail.com>
 *  Copyright (c) contributors
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package net.william278.velocitab.packet;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.ServerInfo;
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import com.velocitypowered.proxy.protocol.packet.UpsertPlayerInfoPacket;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.william278.velocitab.Velocitab;
import net.william278.velocitab.config.Group;
import net.william278.velocitab.player.TabPlayer;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;


public class PlayerChannelHandler extends ChannelDuplexHandler {

    private final Velocitab plugin;
    private final Player player;
    private final BackendTeamTracker backendTeams;

    public PlayerChannelHandler(@NotNull Velocitab plugin, @NotNull Player player) {
        this.plugin = plugin;
        this.player = player;
        this.backendTeams = new BackendTeamTracker(plugin, player);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof final UpdateTeamsPacket updateTeamsPacket && plugin.getSettings().isSendScoreboardPackets()) {
            final ScoreboardManager scoreboardManager = plugin.getScoreboardManager();
            if (!scoreboardManager.handleTeams()) {
                super.write(ctx, msg, promise);
                return;
            }

            // Velocitab may forget its team before the removal is sent
            final boolean internal = scoreboardManager.isInternalTeam(updateTeamsPacket.teamName())
                    || backendTeams.isInternal(updateTeamsPacket.teamName());

            // Fork change: backend teams reach the client, except for players Velocitab has put in its own
            // team there; for those the backend team's nametag visibility is applied to Velocitab's team.
            final List<UpdateTeamsPacket> packets;
            try {
                packets = internal
                        ? backendTeams.handleInternal(updateTeamsPacket)
                        : backendTeams.handleBackend(updateTeamsPacket);
            } catch (Exception e) {
                plugin.getLogger().error("An error occurred while handling team \"{}\" for {}",
                        updateTeamsPacket.teamName(), player.getUsername(), e);
                if (internal || !updateTeamsPacket.hasEntities()
                        || updateTeamsPacket.entities().stream().noneMatch(entity -> plugin.getServer().getPlayer(entity).isPresent())) {
                    super.write(ctx, msg, promise);
                } else {
                    promise.trySuccess();
                }
                return;
            }

            if (packets.isEmpty()) {
                promise.trySuccess();
                return;
            }
            super.write(ctx, packets.get(0), promise);
            for (int i = 1; i < packets.size(); i++) {
                super.write(ctx, packets.get(i), ctx.voidPromise());
            }
            return;
        }
        if (msg instanceof JoinGamePacket) {
            // Fork change: the client starts with an empty scoreboard on every (re)join
            backendTeams.reset();
        }
        if (!(msg instanceof final UpsertPlayerInfoPacket minecraftPacket)) {
            super.write(ctx, msg, promise);
            return;
        }

        try {
            final Optional<TabPlayer> tabPlayer = plugin.getTabList().getTabPlayer(player);
            if (tabPlayer.isEmpty() && !isFutureTabPlayer()) {
                super.write(ctx, msg, promise);
                return;
            }

            if (plugin.getSettings().isRemoveSpectatorEffect() && minecraftPacket.containsAction(UpsertPlayerInfoPacket.Action.UPDATE_GAME_MODE)) {
                forceGameMode(minecraftPacket.getEntries());
            }

            //fix for duplicate entries
            if (minecraftPacket.containsAction(UpsertPlayerInfoPacket.Action.ADD_PLAYER)) {
                minecraftPacket.getEntries().stream()
                        .filter(entry -> entry.getProfile() != null && !entry.getProfile().getId().equals(entry.getProfileId()))
                        .forEach(entry -> entry.setListed(false));
            }

            if (!minecraftPacket.containsAction(UpsertPlayerInfoPacket.Action.ADD_PLAYER) && !minecraftPacket.containsAction(UpsertPlayerInfoPacket.Action.UPDATE_LISTED)) {
                super.write(ctx, msg, promise);
                return;
            }

            if (minecraftPacket.getEntries().stream().allMatch(entry -> entry.getProfile() != null && entry.getProfile().getName().startsWith("CIT"))) {
                super.write(ctx, msg, promise);
                return;
            }

            super.write(ctx, msg, promise);
        } catch (Exception e) {
            plugin.getLogger().error("An error occurred while handling a packet", e);
            super.write(ctx, msg, promise);
        }
    }

    private void forceGameMode(@NotNull List<UpsertPlayerInfoPacket.Entry> entries) {
        entries.stream()
                .filter(entry -> entry.getProfileId() != null && entry.getGameMode() == 3 && !entry.getProfileId().equals(player.getUniqueId()))
                .forEach(entry -> entry.setGameMode(0));
    }

    private boolean isFutureTabPlayer() {
        final String serverName = player.getCurrentServer()
                .map(ServerConnection::getServerInfo)
                .map(ServerInfo::getName)
                .orElse("");

        final Optional<Group> groupOptional = plugin.getTabList().getGroup(serverName);
        return groupOptional.isPresent();
    }
}
