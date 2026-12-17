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
import net.william278.velocitab.Velocitab;
import net.william278.velocitab.packet.UpdateTeamsPacket.NametagVisibility;
import net.william278.velocitab.packet.UpdateTeamsPacket.UpdateMode;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fork change: tracks the scoreboard teams of one client, so that vanilla {@code /team} on the backend
 * keeps working while Velocitab uses teams for sorting and nametags.
 * <p>
 * A backend team packet only leaves out the players that Velocitab has put in its own team on this
 * client (otherwise the client would move them out of it). For those players the nametag visibility
 * of their backend team is applied to the Velocitab team instead. When Velocitab sends no team for a
 * player (1.21.2+ clients with an empty nametag), the backend team reaches the client unchanged.
 * <p>
 * Not thread-safe: only used from the player's channel event loop.
 */
final class BackendTeamTracker {

    private final Velocitab plugin;
    private final Player viewer;

    // backend team name -> nametag visibility
    private final Map<String, NametagVisibility> teams = new HashMap<>();
    // entity name -> backend team name, as the backend sees it
    private final Map<String, String> members = new HashMap<>();
    // entity name -> team name, as the client has it
    private final Map<String, String> clientTeam = new HashMap<>();
    // Velocitab team name -> last info packet from Velocitab, unmodified
    private final Map<String, UpdateTeamsPacket> internalInfo = new HashMap<>();
    // Velocitab team name -> member names
    private final Map<String, Set<String>> internalMembers = new HashMap<>();
    // Velocitab team name -> visibility the client currently has
    private final Map<String, NametagVisibility> sent = new HashMap<>();

    BackendTeamTracker(@NotNull Velocitab plugin, @NotNull Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    boolean isInternal(@NotNull String teamName) {
        return internalMembers.containsKey(teamName);
    }

    void reset() {
        teams.clear();
        members.clear();
        clientTeam.clear();
        internalInfo.clear();
        internalMembers.clear();
        sent.clear();
    }

    /**
     * A Velocitab team packet is about to be sent. Returns the packets to send instead, in order.
     */
    @NotNull
    List<UpdateTeamsPacket> handleInternal(@NotNull UpdateTeamsPacket packet) {
        final String teamName = packet.teamName();
        final List<UpdateTeamsPacket> out = new ArrayList<>();
        switch (packet.mode()) {
            case CREATE_TEAM, UPDATE_INFO -> {
                if (packet.mode() == UpdateMode.CREATE_TEAM) {
                    final Set<String> names = new HashSet<>();
                    internalMembers.put(teamName, names);
                    joinInternal(teamName, names, packet.entities());
                }
                internalInfo.put(teamName, packet);
                final NametagVisibility visibility = resolve(teamName, packet.nametagVisibility());
                sent.put(teamName, visibility);
                out.add(visibility == packet.nametagVisibility() ? packet : copy(packet).nametagVisibility(visibility));
            }
            case ADD_PLAYERS -> {
                joinInternal(teamName, internalMembers.computeIfAbsent(teamName, k -> new HashSet<>()), packet.entities());
                out.add(packet);
                out.addAll(refresh());
            }
            case REMOVE_PLAYERS -> {
                final Set<String> names = internalMembers.computeIfAbsent(teamName, k -> new HashSet<>());
                final List<String> left = packet.entities() != null ? packet.entities() : List.of();
                left.forEach(names::remove);
                left.forEach(name -> clientTeam.remove(name, teamName));
                out.add(packet);
                out.addAll(rejoinBackend(left));
            }
            case REMOVE_TEAM -> {
                final Set<String> names = internalMembers.remove(teamName);
                internalInfo.remove(teamName);
                sent.remove(teamName);
                clientTeam.values().removeIf(teamName::equals);
                out.add(packet);
                if (names != null) {
                    out.addAll(rejoinBackend(names));
                }
            }
        }
        return out;
    }

    /**
     * A backend team packet is about to be sent. Returns the packets to send instead, in order.
     */
    @NotNull
    List<UpdateTeamsPacket> handleBackend(@NotNull UpdateTeamsPacket packet) {
        final String teamName = packet.teamName();
        final List<UpdateTeamsPacket> out = new ArrayList<>();
        switch (packet.mode()) {
            case CREATE_TEAM -> {
                members.values().removeIf(teamName::equals);
                clientTeam.values().removeIf(teamName::equals);
                teams.put(teamName, visibilityOf(packet));
                out.add(copy(packet).entities(joinBackend(teamName, packet.entities())));
            }
            case UPDATE_INFO -> {
                teams.put(teamName, visibilityOf(packet));
                out.add(packet);
            }
            case ADD_PLAYERS -> {
                final List<String> forwarded = joinBackend(teamName, packet.entities());
                if (!forwarded.isEmpty()) {
                    out.add(copy(packet).entities(forwarded));
                }
            }
            case REMOVE_PLAYERS -> {
                final List<String> forwarded = new ArrayList<>();
                if (packet.entities() != null) {
                    for (final String name : packet.entities()) {
                        members.remove(name, teamName);
                        // the client throws if told to remove someone who is not in that team
                        if (clientTeam.remove(name, teamName)) {
                            forwarded.add(name);
                        }
                    }
                }
                if (!forwarded.isEmpty()) {
                    out.add(copy(packet).entities(forwarded));
                }
            }
            case REMOVE_TEAM -> {
                teams.remove(teamName);
                members.values().removeIf(teamName::equals);
                clientTeam.values().removeIf(teamName::equals);
                out.add(packet);
            }
        }
        out.addAll(refresh());
        return out;
    }

    private void joinInternal(@NotNull String teamName, @NotNull Set<String> names, List<String> entities) {
        if (entities != null) {
            names.addAll(entities);
            entities.forEach(name -> clientTeam.put(name, teamName));
        }
    }

    // records backend membership; returns the names the client should be told about
    @NotNull
    private List<String> joinBackend(@NotNull String teamName, List<String> entities) {
        final List<String> forwarded = new ArrayList<>();
        if (entities == null) {
            return forwarded;
        }
        for (final String name : entities) {
            members.put(name, teamName);
            final String current = clientTeam.get(name);
            if (current != null && internalMembers.containsKey(current)) {
                continue;
            }
            clientTeam.put(name, teamName);
            forwarded.add(name);
        }
        return forwarded;
    }

    // players that just left a Velocitab team go back into their backend team on the client
    @NotNull
    private List<UpdateTeamsPacket> rejoinBackend(@NotNull Iterable<String> names) {
        final Map<String, List<String>> byTeam = new HashMap<>();
        for (final String name : names) {
            final String backendTeam = members.get(name);
            if (backendTeam != null && !clientTeam.containsKey(name)) {
                clientTeam.put(name, backendTeam);
                byTeam.computeIfAbsent(backendTeam, k -> new ArrayList<>()).add(name);
            }
        }
        final List<UpdateTeamsPacket> out = new ArrayList<>();
        byTeam.forEach((teamName, list) -> out.add(UpdateTeamsPacket.addToTeam(plugin, teamName, list.toArray(String[]::new))));
        return out;
    }

    // Velocitab teams whose visibility for this client changed, as UPDATE_INFO packets
    @NotNull
    private List<UpdateTeamsPacket> refresh() {
        final List<UpdateTeamsPacket> out = new ArrayList<>();
        internalInfo.forEach((teamName, info) -> {
            final NametagVisibility visibility = resolve(teamName, info.nametagVisibility());
            if (visibility != sent.get(teamName)) {
                sent.put(teamName, visibility);
                out.add(copy(info).mode(UpdateMode.UPDATE_INFO).entities(null).nametagVisibility(visibility));
            }
        });
        return out;
    }

    // Velocitab's own visibility, hidden if a member's backend team hides it from this client
    @NotNull
    private NametagVisibility resolve(@NotNull String internalTeam, @NotNull NametagVisibility base) {
        final Set<String> names = internalMembers.get(internalTeam);
        if (names == null) {
            return base;
        }
        final String viewerTeam = members.get(viewer.getUsername());
        for (final String name : names) {
            final String backendTeam = members.get(name);
            if (backendTeam == null) {
                continue;
            }
            final boolean sameTeam = backendTeam.equals(viewerTeam);
            final boolean hidden = switch (teams.getOrDefault(backendTeam, NametagVisibility.ALWAYS)) {
                case ALWAYS -> false;
                case NEVER -> true;
                case HIDE_FOR_OTHER_TEAMS -> !sameTeam;
                case HIDE_FOR_OWN_TEAM -> sameTeam;
            };
            if (hidden) {
                return NametagVisibility.NEVER;
            }
        }
        return base;
    }

    @NotNull
    private static NametagVisibility visibilityOf(@NotNull UpdateTeamsPacket packet) {
        return packet.nametagVisibility() != null ? packet.nametagVisibility() : NametagVisibility.ALWAYS;
    }

    // Velocitab may send one packet instance to many players, so never modify the original
    @NotNull
    private static UpdateTeamsPacket copy(@NotNull UpdateTeamsPacket packet) {
        return new UpdateTeamsPacket(packet.plugin(), packet.teamName(), packet.mode(), packet.displayName(),
                packet.friendlyFlags(), packet.nametagVisibility(), packet.collisionRule(), packet.color(),
                packet.prefix(), packet.suffix(), packet.entities());
    }

}
