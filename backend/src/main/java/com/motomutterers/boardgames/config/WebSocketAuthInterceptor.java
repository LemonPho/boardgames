package com.motomutterers.boardgames.config;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.stereotype.Component;

import com.motomutterers.boardgames.auth.services.JwtService;
import com.motomutterers.boardgames.rooms.exceptions.RoomExpiredException;
import com.motomutterers.boardgames.rooms.exceptions.RoomNotFoundException;
import com.motomutterers.boardgames.rooms.model.Room.Room;
import com.motomutterers.boardgames.rooms.model.Room.RoomUser;
import com.motomutterers.boardgames.rooms.model.Room.RoomUserRoles;
import com.motomutterers.boardgames.rooms.model.Room.RoomUserStatus;
import com.motomutterers.boardgames.rooms.repository.RoomUserRepository;
import com.motomutterers.boardgames.rooms.services.RoomsUtilityService;
import com.motomutterers.boardgames.teams.models.Team;
import com.motomutterers.boardgames.user.UserRepository;
import com.motomutterers.boardgames.user.model.User;

@Component
public class WebSocketAuthInterceptor implements ChannelInterceptor {
    // Prefix of every SUBSCRIBE rejection; part of the contract with the frontend.
    static final String SUBSCRIPTION_DENIED = "Subscription denied: ";

    private static final Pattern NOTIFICATIONS_TOPIC = Pattern.compile("^/topic/notifications/([^/]+)$");
    private static final Pattern ROOM_TOPIC = Pattern.compile("^/topic/rooms/([^/]+)$");
    private static final Pattern SESSION_ADMIN_TOPIC = Pattern.compile("^/topic/sessions/([^/]+)/admin$");
    private static final Pattern SESSION_TEAM_TOPIC = Pattern.compile("^/topic/sessions/([^/]+)/teams/([^/]+)$");

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final RoomsUtilityService roomsUtilityService;
    private final RoomUserRepository roomUserRepository;

    public WebSocketAuthInterceptor(
        JwtService jwtService,
        UserRepository userRepository,
        RoomsUtilityService roomsUtilityService,
        RoomUserRepository roomUserRepository
    ) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.roomsUtilityService = roomsUtilityService;
        this.roomUserRepository = roomUserRepository;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) return message;

        if (StompCommand.CONNECT.equals(accessor.getCommand())) {
            handleConnect(accessor);
        } else if (StompCommand.SUBSCRIBE.equals(accessor.getCommand())) {
            handleSubscribe(accessor);
        }

        return message;
    }

    private void handleConnect(StompHeaderAccessor accessor) {
        String authHeader = accessor.getFirstNativeHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new IllegalArgumentException("Missing or invalid Authorization header");
        }

        String token = authHeader.substring(7);
        if (!jwtService.isTokenValid(token)) {
            throw new IllegalArgumentException("Invalid token");
        }

        String userId = jwtService.extractUserId(token);
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(userId, null, null);
        accessor.setUser(auth);
    }

    // Explicit allow rules; anything not matched is denied. Every denial message starts
    // with SUBSCRIPTION_DENIED, which the client relies on to stop reconnecting (a
    // denied subscription would otherwise loop forever).
    private void handleSubscribe(StompHeaderAccessor accessor) {
        String destination = accessor.getDestination();
        if (destination == null) {
            throw denied("unknown destination");
        }

        // Liveness probe (WebSocketPingController); any authenticated session may use it.
        if (destination.equals("/app/ping")) {
            if (accessor.getUser() == null) {
                throw denied("not authenticated");
            }
            return;
        }

        // A user may only subscribe to their own personal notification topic,
        // which is keyed by their (unique) username.
        Matcher notifications = NOTIFICATIONS_TOPIC.matcher(destination);
        if (notifications.matches()) {
            User user = requireUser(accessor);
            if (!user.getUsername().equals(notifications.group(1))) {
                throw denied("you can only subscribe to your own notifications");
            }
            return;
        }

        // Room updates carry the player list, so only the people who can see the room
        // over REST get them: active players and pending invitees, not those who declined.
        Matcher rooms = ROOM_TOPIC.matcher(destination);
        if (rooms.matches()) {
            RoomUser roomUser = requireRoomUser(accessor, rooms.group(1));
            if (roomUser.getStatus() == RoomUserStatus.DECLINED) {
                throw denied("not a member of this room");
            }
            return;
        }

        // All teams' values: the room admin only.
        Matcher admin = SESSION_ADMIN_TOPIC.matcher(destination);
        if (admin.matches()) {
            RoomUser roomUser = requireRoomUser(accessor, admin.group(1));
            if (roomUser.getRole() != RoomUserRoles.ADMIN) {
                throw denied("only the room admin can subscribe to the admin topic");
            }
            return;
        }

        // One team's values: that team's player, or the admin.
        Matcher team = SESSION_TEAM_TOPIC.matcher(destination);
        if (team.matches()) {
            RoomUser roomUser = requireRoomUser(accessor, team.group(1));
            if (roomUser.getRole() == RoomUserRoles.ADMIN) return;
            Team ownTeam = roomUser.getTeam();
            if (ownTeam == null || !ownTeam.getId().toString().equals(team.group(2))) {
                throw denied("you can only subscribe to your own team's topic");
            }
            return;
        }

        // Includes the bare /topic/sessions/{room}, which nothing subscribes to.
        throw denied("unknown destination");
    }

    private User requireUser(StompHeaderAccessor accessor) {
        if (!(accessor.getUser() instanceof UsernamePasswordAuthenticationToken auth)) {
            throw denied("not authenticated");
        }
        UUID userId;
        try {
            userId = UUID.fromString(auth.getName());
        } catch (IllegalArgumentException e) {
            throw denied("not authenticated");
        }
        return userRepository.findById(userId)
            .orElseThrow(() -> denied("user not found"));
    }

    private RoomUser requireRoomUser(StompHeaderAccessor accessor, String roomName) {
        User user = requireUser(accessor);
        Room room;
        try {
            room = roomsUtilityService.getRoomByName(roomName);
        } catch (RoomNotFoundException e) {
            throw denied("room not found");
        } catch (RoomExpiredException e) {
            throw denied("room expired");
        }
        return roomUserRepository.findByUserAndRoom(user, room)
            .orElseThrow(() -> denied("not a member of this room"));
    }

    private static IllegalArgumentException denied(String reason) {
        return new IllegalArgumentException(SUBSCRIPTION_DENIED + reason);
    }
}
