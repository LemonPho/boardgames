package com.motomutterers.boardgames.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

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

class WebSocketAuthInterceptorTest {
    private static final String ROOM = "room1";

    private JwtService jwtService;
    private UserRepository userRepository;
    private RoomsUtilityService roomsUtilityService;
    private RoomUserRepository roomUserRepository;
    private WebSocketAuthInterceptor interceptor;
    private final MessageChannel channel = mock(MessageChannel.class);

    private Room room;
    private UUID userId;
    private User user;

    @BeforeEach
    void setUp() {
        jwtService = mock(JwtService.class);
        userRepository = mock(UserRepository.class);
        roomsUtilityService = mock(RoomsUtilityService.class);
        roomUserRepository = mock(RoomUserRepository.class);
        interceptor = new WebSocketAuthInterceptor(jwtService, userRepository, roomsUtilityService, roomUserRepository);

        room = mock(Room.class);
        when(roomsUtilityService.getRoomByName(ROOM)).thenReturn(room);

        userId = UUID.randomUUID();
        user = mock(User.class);
        when(user.getUsername()).thenReturn("alice");
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
    }

    // --- helpers ---

    private Principal principal() {
        return new UsernamePasswordAuthenticationToken(userId.toString(), null, null);
    }

    private Message<byte[]> subscribe(String destination, Principal principal) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        accessor.setDestination(destination);
        accessor.setUser(principal);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private void assertAllowed(String destination) {
        assertDoesNotThrow(() -> interceptor.preSend(subscribe(destination, principal()), channel));
    }

    private void assertDenied(String destination, Principal principal) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> interceptor.preSend(subscribe(destination, principal), channel));
        assertTrue(e.getMessage().startsWith("Subscription denied: "), e.getMessage());
    }

    private void assertDenied(String destination) {
        assertDenied(destination, principal());
    }

    private RoomUser member(RoomUserRoles role, RoomUserStatus status, Team team) {
        RoomUser roomUser = new RoomUser();
        roomUser.setRole(role);
        roomUser.setStatus(status);
        roomUser.setTeam(team);
        when(roomUserRepository.findByUserAndRoom(user, room)).thenReturn(Optional.of(roomUser));
        return roomUser;
    }

    private Team team(UUID id) {
        Team team = mock(Team.class);
        when(team.getId()).thenReturn(id);
        return team;
    }

    // --- ping ---

    @Test
    void pingAllowedWhenAuthenticated() {
        assertAllowed("/app/ping");
    }

    @Test
    void pingDeniedWhenNotAuthenticated() {
        assertDenied("/app/ping", null);
    }

    // --- rooms ---

    @Test
    void roomTopicAllowedForActiveMember() {
        member(RoomUserRoles.PLAYER, RoomUserStatus.ACTIVE, null);
        assertAllowed("/topic/rooms/" + ROOM);
    }

    @Test
    void roomTopicAllowedForPendingInvitee() {
        member(RoomUserRoles.PLAYER, RoomUserStatus.PENDING_INVITE, null);
        assertAllowed("/topic/rooms/" + ROOM);
    }

    @Test
    void roomTopicDeniedForDeclinedInvitee() {
        member(RoomUserRoles.PLAYER, RoomUserStatus.DECLINED, null);
        assertDenied("/topic/rooms/" + ROOM);
    }

    @Test
    void roomTopicDeniedForNonMember() {
        when(roomUserRepository.findByUserAndRoom(user, room)).thenReturn(Optional.empty());
        assertDenied("/topic/rooms/" + ROOM);
    }

    @Test
    void roomTopicDeniedForUnknownRoom() {
        when(roomsUtilityService.getRoomByName("nope")).thenThrow(new RoomNotFoundException("Room not found"));
        assertDenied("/topic/rooms/nope");
    }

    @Test
    void roomTopicDeniedForExpiredRoom() {
        when(roomsUtilityService.getRoomByName("old")).thenThrow(new RoomExpiredException("expired"));
        assertDenied("/topic/rooms/old");
    }

    @Test
    void roomTopicDeniedWhenNotAuthenticated() {
        assertDenied("/topic/rooms/" + ROOM, null);
    }

    @Test
    void roomTopicDeniedWhenUserMissing() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());
        assertDenied("/topic/rooms/" + ROOM);
    }

    // --- notifications ---

    @Test
    void ownNotificationsAllowed() {
        assertAllowed("/topic/notifications/alice");
    }

    @Test
    void otherUsersNotificationsDenied() {
        assertDenied("/topic/notifications/bob");
    }

    // --- admin topic ---

    @Test
    void adminTopicAllowedForAdmin() {
        member(RoomUserRoles.ADMIN, RoomUserStatus.ACTIVE, null);
        assertAllowed("/topic/sessions/" + ROOM + "/admin");
    }

    @Test
    void adminTopicDeniedForPlayer() {
        member(RoomUserRoles.PLAYER, RoomUserStatus.ACTIVE, team(UUID.randomUUID()));
        assertDenied("/topic/sessions/" + ROOM + "/admin");
    }

    // --- team topic ---

    @Test
    void ownTeamTopicAllowed() {
        UUID teamId = UUID.randomUUID();
        member(RoomUserRoles.PLAYER, RoomUserStatus.ACTIVE, team(teamId));
        assertAllowed("/topic/sessions/" + ROOM + "/teams/" + teamId);
    }

    @Test
    void otherTeamTopicDeniedForPlayer() {
        member(RoomUserRoles.PLAYER, RoomUserStatus.ACTIVE, team(UUID.randomUUID()));
        assertDenied("/topic/sessions/" + ROOM + "/teams/" + UUID.randomUUID());
    }

    @Test
    void otherTeamTopicAllowedForAdmin() {
        member(RoomUserRoles.ADMIN, RoomUserStatus.ACTIVE, team(UUID.randomUUID()));
        assertAllowed("/topic/sessions/" + ROOM + "/teams/" + UUID.randomUUID());
    }

    @Test
    void teamTopicDeniedForNonMember() {
        when(roomUserRepository.findByUserAndRoom(user, room)).thenReturn(Optional.empty());
        assertDenied("/topic/sessions/" + ROOM + "/teams/" + UUID.randomUUID());
    }

    // --- deny by default ---

    @Test
    void bareSessionTopicDenied() {
        assertDenied("/topic/sessions/" + ROOM);
    }

    @Test
    void unknownDestinationDenied() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> interceptor.preSend(subscribe("/topic/whatever", principal()), channel));
        assertEquals("Subscription denied: unknown destination", e.getMessage());
    }

    @Test
    void lookalikeDestinationsDenied() {
        member(RoomUserRoles.ADMIN, RoomUserStatus.ACTIVE, null);
        assertDenied("/topic/rooms/" + ROOM + "/extra");
        assertDenied("/topic/sessions/" + ROOM + "/admin/extra");
        assertDenied("/app/ping/extra");
    }

    // --- CONNECT (unchanged) ---

    private Message<byte[]> connect(String authorization) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        if (authorization != null) accessor.addNativeHeader("Authorization", authorization);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void connectWithInvalidTokenThrowsInvalidToken() {
        when(jwtService.isTokenValid("bad")).thenReturn(false);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> interceptor.preSend(connect("Bearer bad"), channel));
        assertEquals("Invalid token", e.getMessage());
    }

    @Test
    void connectWithoutHeaderThrowsMissingHeader() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> interceptor.preSend(connect(null), channel));
        assertEquals("Missing or invalid Authorization header", e.getMessage());
    }

    @Test
    void connectWithValidTokenSetsPrincipal() {
        when(jwtService.isTokenValid("good")).thenReturn(true);
        when(jwtService.extractUserId("good")).thenReturn(userId.toString());
        Message<byte[]> message = connect("Bearer good");
        interceptor.preSend(message, channel);
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
        assertEquals(userId.toString(), accessor.getUser().getName());
    }
}
