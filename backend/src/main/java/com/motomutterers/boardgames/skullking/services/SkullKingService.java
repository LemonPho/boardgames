package com.motomutterers.boardgames.skullking.services;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import com.motomutterers.boardgames.exceptions.BadActionException;
import com.motomutterers.boardgames.exceptions.UnauthorizedException;
import com.motomutterers.boardgames.rooms.model.Room.Room;
import com.motomutterers.boardgames.rooms.model.Room.RoomStatus;
import com.motomutterers.boardgames.rooms.model.Room.RoomUser;
import com.motomutterers.boardgames.rooms.model.Room.RoomUserRoles;
import com.motomutterers.boardgames.rooms.events.RoomUpdatedEvent;
import com.motomutterers.boardgames.rooms.services.RoomsUtilityService;
import com.motomutterers.boardgames.sessions.models.session.Session;
import com.motomutterers.boardgames.sessions.models.session.SessionStatus;
import com.motomutterers.boardgames.sessions.models.sessionevent.SessionEvent;
import com.motomutterers.boardgames.sessions.models.sessionevent.SessionEventPayload;
import com.motomutterers.boardgames.sessions.models.sessionevent.SessionEventType;
import com.motomutterers.boardgames.sessions.models.teamsessionevent.TeamSessionEventPayload;
import com.motomutterers.boardgames.sessions.models.teamsessionevent.TeamSessionEventType;
import com.motomutterers.boardgames.sessions.repositories.TeamSessionEventRepository;
import com.motomutterers.boardgames.sessions.services.SessionEventService;
import com.motomutterers.boardgames.sessions.services.SessionUtilitysService;
import com.motomutterers.boardgames.sessions.services.TeamSessionEventService;
import com.motomutterers.boardgames.sessions.services.TeamSessionEventService.WriteMode;
import com.motomutterers.boardgames.skullking.dto.CorrectBidsRequest;
import com.motomutterers.boardgames.skullking.dto.CorrectBonusRequest;
import com.motomutterers.boardgames.skullking.dto.CorrectTricksRequest;
import com.motomutterers.boardgames.skullking.dto.RoundHistoryResponse;
import com.motomutterers.boardgames.skullking.dto.ScoreboardPlayerType;
import com.motomutterers.boardgames.skullking.dto.ScoreboardResponse;
import com.motomutterers.boardgames.skullking.dto.RoundHistoryTeamResponse;
import com.motomutterers.boardgames.skullking.dto.SkullKingStateResponse;
import com.motomutterers.boardgames.skullking.dto.SubmitBidRequest;
import com.motomutterers.boardgames.skullking.dto.SubmitResultResponse;
import com.motomutterers.boardgames.skullking.dto.SubmitBonusPointsRequest;
import com.motomutterers.boardgames.skullking.dto.SubmitTrickResultRequest;
import com.motomutterers.boardgames.skullking.dto.TeamBonusResponse;
import com.motomutterers.boardgames.skullking.events.SkullKingStateChangedEvent;
import com.motomutterers.boardgames.teams.models.Team;
import com.motomutterers.boardgames.teams.services.TeamUtilityService;
import com.motomutterers.boardgames.user.model.User;
import com.motomutterers.boardgames.user.services.UserService;

import jakarta.transaction.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class SkullKingService {
    private static final int MAX_ROUNDS = 10;
    // Base deck: 56 suited (4×14) + 14 special. Advanced play adds Loot ×2, Kraken,
    // and White Whale (+4). Deck size caps how many cards each player can be dealt.
    private static final int BASE_DECK_SIZE = 70;
    private static final int ADVANCED_DECK_SIZE = 74;

    // How long after a transition a submit for the phase that just closed is still accepted.
    // Measured on the server (the next phase event's createdAt), never from client clocks.
    private static final Duration PHASE_GRACE = Duration.ofSeconds(1);
    private static final String PHASE_MOVED_ON_MESSAGE = "The phase moved on — your change wasn't saved";

    // Which bonuses a team may earn for a round. LOOT_ONLY covers a made zero bid: it
    // won no tricks so it captured nothing, but a Loot alliance needs no won trick.
    private enum BonusEligibility { NONE, LOOT_ONLY, FULL }

    private final UserService userService;
    private final RoomsUtilityService roomsUtilityService;
    private final SessionUtilitysService sessionUtilitysService;
    private final TeamUtilityService teamUtilityService;
    private final SessionEventService sessionEventService;
    private final TeamSessionEventService teamSessionEventService;
    private final TeamSessionEventRepository teamSessionEventRepository;
    private final SkullKingStateBuilder stateBuilder;
    private final ObjectMapper objectMapper;

    @Autowired
    ApplicationEventPublisher eventPublisher;

    public SkullKingService(
        UserService userService,
        RoomsUtilityService roomsUtilityService,
        SessionUtilitysService sessionUtilitysService,
        TeamUtilityService teamUtilityService,
        SessionEventService sessionEventService,
        TeamSessionEventService teamSessionEventService,
        TeamSessionEventRepository teamSessionEventRepository,
        SkullKingStateBuilder stateBuilder,
        ObjectMapper objectMapper
    ){
        this.userService = userService;
        this.roomsUtilityService = roomsUtilityService;
        this.sessionUtilitysService = sessionUtilitysService;
        this.teamUtilityService = teamUtilityService;
        this.sessionEventService = sessionEventService;
        this.teamSessionEventService = teamSessionEventService;
        this.teamSessionEventRepository = teamSessionEventRepository;
        this.stateBuilder = stateBuilder;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void createInitialRound(Session session){
        // Randomly choose which seat (in join order) leads the first round.
        List<Team> ordered = orderedTeams(session);
        String startingTeamId = ordered.isEmpty()
            ? null
            : ordered.get(ThreadLocalRandom.current().nextInt(ordered.size())).getId().toString();

        sessionEventService.createSessionEvent(session, SessionEventType.BIDS, new SessionEventPayload.Bids(1, cardCountForRound(session, 1), startingTeamId));
    }

    // Cards dealt per player in a round. Normally the round number, but the deck is
    // finite, so a full table can't be dealt `round` cards each in the late rounds —
    // cap at how many the deck allows everyone to receive equally. The advanced-cards
    // room setting enlarges the deck.
    private int cardCountForRound(Session session, int round){
        int players = Math.max(1, session.getTeams().size());
        boolean advanced = session.getRoom().getConfiguration() != null
            && session.getRoom().getConfiguration().getAdvancedCards();
        int deckSize = advanced ? ADVANCED_DECK_SIZE : BASE_DECK_SIZE;
        return Math.min(round, deckSize / players);
    }

    // Teams in stable display/turn order (by seat position). Delegates to the
    // shared TeamUtilityService so ordering lives in one place.
    private List<Team> orderedTeams(Session session){
        return teamUtilityService.orderedTeams(session);
    }

    // The leader of the next round is the next seat in join order after this round's leader.
    private String nextRoundStartingTeamId(Session session, String currentStartingTeamId){
        List<Team> ordered = orderedTeams(session);
        if(ordered.isEmpty()) return null;

        int currentIndex = 0;
        for(int i = 0; i < ordered.size(); i++){
            if(ordered.get(i).getId().toString().equals(currentStartingTeamId)){
                currentIndex = i;
                break;
            }
        }
        return ordered.get((currentIndex + 1) % ordered.size()).getId().toString();
    }

    @Transactional
    public SkullKingStateResponse getState(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        RoomUser roomUser = roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);
        boolean isAdmin = roomUser.getRole().equals(RoomUserRoles.ADMIN);

        // Loading or reconnecting to the game keeps the room alive so an active
        // in-person game isn't expired between server actions.
        roomsUtilityService.updateRoomLastUpdated(room);

        return stateBuilder.buildState(session, roomUser, isAdmin);
    }

    // Final standings for a room's session (works for completed sessions, unlike
    // getState which only resolves IN_PROGRESS). Backs the final scoreboard page.
    // Once the session is COMPLETED, the results are viewable by any signed-in user (e.g.
    // from someone's profile match history); while it's still being played, only the
    // room's members may see the standings. The endpoint itself stays authenticated.
    @Transactional
    public ScoreboardResponse getScoreboard(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        Session session = sessionUtilitysService.getOrThrowSessionByRoomAnyStatus(room);
        if(!session.getStatus().equals(SessionStatus.COMPLETED)){
            roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        }

        List<Team> ranked = session.getTeams().stream()
            .sorted(Comparator.comparingLong(Team::getFinalScore).reversed())
            .toList();

        List<ScoreboardResponse.ScoreboardTeamResponse> teamRows = ranked.stream()
            .map(team -> {
                // Standard competition ranking: ties share the better placement.
                int placement = (int) ranked.stream()
                    .filter(t -> t.getFinalScore() > team.getFinalScore())
                    .count() + 1;
                RoomUser roomUser = team.getRoomUser();
                return new ScoreboardResponse.ScoreboardTeamResponse(
                    team.getId().toString(),
                    roomUser != null ? roomUser.getDisplayName() : null,
                    profileUsername(roomUser),
                    scoreboardPlayerType(roomUser),
                    team.getFinalScore(),
                    placement,
                    placement == 1);
            })
            .toList();

        return new ScoreboardResponse(
            room.getName(),
            room.getGame().getName(),
            session.getStatus().equals(SessionStatus.COMPLETED),
            session.getEndedAt(),
            teamRows);
    }

    // Only a live account has a profile page. An anonymous placeholder has no
    // account, and a deleted one has no page to visit — both report null so the
    // frontend renders a plain name instead of a dead link.
    private String profileUsername(RoomUser roomUser){
        if(roomUser == null || roomUser.getUser() == null) return null;
        return roomUser.getUser().isDeleted() ? null : roomUser.getUser().getUsername();
    }

    private ScoreboardPlayerType scoreboardPlayerType(RoomUser roomUser){
        if(roomUser == null || roomUser.getUser() == null) return ScoreboardPlayerType.ANONYMOUS;
        return roomUser.getUser().isDeleted() ? ScoreboardPlayerType.DELETED : ScoreboardPlayerType.ACTIVE;
    }

    public RoundHistoryResponse getRoundHistory(String roomName, int round, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        // Each round is a run of session events (BIDS → IN_PROGRESS → TRICK_RESULTS →
        // BONUS_POINTS), each payload carrying its round number. Corrections overwrite
        // team events in place, so there's exactly one session event of each type per round.
        List<SessionEvent> events = sessionEventService.findAllEvents(session);

        SessionEvent bidsEvent = findRoundEvent(events, round, SessionEventType.BIDS);
        if(bidsEvent == null){
            throw new BadActionException("Round " + round + " has not started yet");
        }
        SessionEvent trickResultsEvent = findRoundEvent(events, round, SessionEventType.TRICK_RESULTS);
        SessionEvent bonusEvent = findRoundEvent(events, round, SessionEventType.BONUS_POINTS);

        SessionEventPayload.Bids bidsPayload = objectMapper.readValue(bidsEvent.getPayload(), SessionEventPayload.Bids.class);
        boolean completed = bonusEvent != null;
        boolean krakenPlayed = trickResultsEvent != null
            && objectMapper.readValue(trickResultsEvent.getPayload(), SessionEventPayload.TrickResults.class).krakenPlayed();

        List<RoundHistoryTeamResponse> teamRows = orderedTeams(session).stream()
            .map(team -> buildRoundTeamRow(team, bidsPayload.cardCount(), bidsEvent, trickResultsEvent, bonusEvent))
            .toList();

        return new RoundHistoryResponse(bidsPayload.round(), bidsPayload.cardCount(), completed, krakenPlayed, bidsPayload.startingTeamId(), teamRows);
    }

    // --- Past-round corrections (admin only; each section validated and saved as a set) ---

    @Transactional
    public void correctBids(String roomName, int round, CorrectBidsRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent bidsEvent = requireRoundEvent(session, round, SessionEventType.BIDS);
        int cardCount = roundCardCount(bidsEvent);

        for(CorrectBidsRequest.TeamValue tv : request.getTeams()){
            if(tv.getValue() < 0 || tv.getValue() > cardCount){
                throw new BadActionException("Bid must be between 0 and " + cardCount);
            }
        }

        for(CorrectBidsRequest.TeamValue tv : request.getTeams()){
            Team team = teamUtilityService.getOrThrowTeamById(tv.getTeamId());
            // AUTHORITY: a reviewed batch save always applies, and its version bump makes any
            // out-of-date live save for this phase be rejected afterwards.
            teamSessionEventService.writeTeamSessionEvent(
                session, bidsEvent, team, TeamSessionEventType.BIDS,
                new TeamSessionEventPayload.Bids(tv.getValue()), WriteMode.AUTHORITY, null);
        }

        // A team that becomes ineligible keeps its stored bonus untouched; scoring
        // already ignores bonuses the team isn't eligible for (all of them on a missed
        // bid, everything but Loot on a made zero bid), so the bonus simply reappears
        // if the team qualifies again.
        recomputeScores(session, false);
        publishStateChanged(room, session);
    }

    @Transactional
    public void correctTricks(String roomName, int round, CorrectTricksRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent bidsEvent = requireRoundEvent(session, round, SessionEventType.BIDS);
        SessionEvent tricksEvent = requireRoundEvent(session, round, SessionEventType.TRICK_RESULTS);
        int cardCount = roundCardCount(bidsEvent);
        SessionEventPayload.TrickResults phase = objectMapper.readValue(tricksEvent.getPayload(), SessionEventPayload.TrickResults.class);
        int expected = expectedTrickTotal(phase);

        int total = 0;
        for(CorrectTricksRequest.TeamValue tv : request.getTeams()){
            if(tv.getValue() < 0 || tv.getValue() > cardCount){
                throw new BadActionException("Tricks won must be between 0 and " + cardCount);
            }
            total += tv.getValue();
        }
        if(total != expected){
            throw new BadActionException("Total tricks won (" + total + ") must equal " + expected + trickTotalReason(phase));
        }

        for(CorrectTricksRequest.TeamValue tv : request.getTeams()){
            Team team = teamUtilityService.getOrThrowTeamById(tv.getTeamId());
            teamSessionEventService.writeTeamSessionEvent(
                session, tricksEvent, team, TeamSessionEventType.TRICK_RESULTS,
                new TeamSessionEventPayload.TrickResults(tv.getValue()), WriteMode.AUTHORITY, null);
        }

        // Ineligible teams keep their stored bonus (see correctBids) — scoring ignores
        // it while ineligible and restores it if the team qualifies again.
        recomputeScores(session, false);
        publishStateChanged(room, session);
    }

    @Transactional
    public void setKraken(String roomName, int round, boolean krakenPlayed, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent tricksEvent = requireRoundEvent(session, round, SessionEventType.TRICK_RESULTS);
        SessionEventPayload.TrickResults phase = objectMapper.readValue(tricksEvent.getPayload(), SessionEventPayload.TrickResults.class);

        sessionEventService.updatePayload(
            tricksEvent,
            new SessionEventPayload.TrickResults(phase.round(), phase.cardCount(), phase.startingTeamId(), krakenPlayed));

        publishStateChanged(room, session);
    }

    @Transactional
    public void correctBonus(String roomName, int round, CorrectBonusRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent bidsEvent = requireRoundEvent(session, round, SessionEventType.BIDS);
        SessionEvent tricksEvent = requireRoundEvent(session, round, SessionEventType.TRICK_RESULTS);
        SessionEvent bonusEvent = requireRoundEvent(session, round, SessionEventType.BONUS_POINTS);

        for(CorrectBonusRequest.TeamBonusValue tv : request.getTeams()){
            validateBonusRange(tv);
            BonusEligibility eligibility = roundBonusEligibility(bidsEvent, tricksEvent, tv.getTeamId());
            if(eligibility == BonusEligibility.NONE && bonusHasAny(tv)){
                throw new BadActionException("A team can only earn bonus points if it made a bid of one or more");
            }
            if(eligibility == BonusEligibility.LOOT_ONLY && bonusHasNonLoot(tv)){
                throw new BadActionException("A zero bid can only earn Loot bonus points");
            }
        }

        int lootTotal = request.getTeams().stream().mapToInt(CorrectBonusRequest.TeamBonusValue::getLoot).sum();
        int lootMax = request.getTeams().stream().mapToInt(CorrectBonusRequest.TeamBonusValue::getLoot).max().orElse(0);
        validateLoot(lootTotal, lootMax);

        validateBonusCardLimits(
            request.getTeams().stream().mapToInt(CorrectBonusRequest.TeamBonusValue::getStandardFourteens).sum(),
            (int) request.getTeams().stream().filter(CorrectBonusRequest.TeamBonusValue::getBlackFourteen).count(),
            request.getTeams().stream().mapToInt(CorrectBonusRequest.TeamBonusValue::getMermaidsByPirate).sum(),
            request.getTeams().stream().mapToInt(CorrectBonusRequest.TeamBonusValue::getPiratesBySkullKing).sum(),
            (int) request.getTeams().stream().filter(CorrectBonusRequest.TeamBonusValue::getSkullKingByMermaid).count());

        for(CorrectBonusRequest.TeamBonusValue tv : request.getTeams()){
            Team team = teamUtilityService.getOrThrowTeamById(tv.getTeamId());
            teamSessionEventService.writeTeamSessionEvent(
                session, bonusEvent, team, TeamSessionEventType.BONUS_POINTS,
                new TeamSessionEventPayload.BonusPoints(
                    tv.getStandardFourteens(), tv.getBlackFourteen(), tv.getMermaidsByPirate(),
                    tv.getPiratesBySkullKing(), tv.getSkullKingByMermaid(), tv.getLoot()),
                WriteMode.AUTHORITY, null);
        }

        recomputeScores(session, false);
        publishStateChanged(room, session);
    }

    private SessionEvent requireRoundEvent(Session session, int round, SessionEventType type){
        SessionEvent event = findRoundEvent(sessionEventService.findAllEvents(session), round, type);
        if(event == null){
            throw new BadActionException("Round " + round + " does not have a " + type + " phase to correct");
        }
        return event;
    }

    private int roundCardCount(SessionEvent bidsEvent){
        return objectMapper.readValue(bidsEvent.getPayload(), SessionEventPayload.Bids.class).cardCount();
    }

    private BonusEligibility roundBonusEligibility(SessionEvent bidsEvent, SessionEvent tricksEvent, String teamId){
        Integer bid = teamValueById(bidsEvent, teamId, TeamSessionEventType.BIDS);
        Integer tricksWon = teamValueById(tricksEvent, teamId, TeamSessionEventType.TRICK_RESULTS);
        return bonusEligibility(bid, tricksWon);
    }

    // Who may earn which bonuses. MIRRORED in frontend types/skull-king.ts bonusEligibility.
    // A made positive bid earns everything. A made zero bid won no tricks, so it captured
    // no cards (no 14s or capture bonuses), but it may still have played Loot into an
    // alliance with a trick winner. A missed bid (or missing values) earns nothing.
    private BonusEligibility bonusEligibility(Integer bid, Integer tricksWon){
        if(bid == null || tricksWon == null || !bid.equals(tricksWon)) return BonusEligibility.NONE;
        return bid == 0 ? BonusEligibility.LOOT_ONLY : BonusEligibility.FULL;
    }

    // Recomputes every team's finalScore from scratch over FINISHED rounds only. This is
    // the single source of truth for scores — used after finishing a round and after any
    // correction — so edits can never drift from the accumulator.
    // A round is finished once its BONUS_POINTS phase has been closed by finishRound, i.e. its
    // BONUS_POINTS event exists and isn't the current event. finishRound passes
    // includeCurrentRound=true because it is finishing the current round in this transaction.
    // Corrections pass false so an in-progress round is never scored early.
    private void recomputeScores(Session session, boolean includeCurrentRound){
        // Ordered by sequence ascending, so the current event is the last element.
        List<SessionEvent> events = sessionEventService.findAllEvents(session);
        SessionEvent currentEvent = events.isEmpty() ? null : events.get(events.size() - 1);

        List<Integer> rounds = events.stream()
            .filter(e -> e.getType().equals(SessionEventType.BIDS))
            .map(this::eventRound)
            .distinct()
            .toList();

        for(Team team : session.getTeams()){
            long total = 0;
            for(int round : rounds){
                SessionEvent bidsEvent = findRoundEvent(events, round, SessionEventType.BIDS);
                SessionEvent tricksEvent = findRoundEvent(events, round, SessionEventType.TRICK_RESULTS);
                SessionEvent bonusEvent = findRoundEvent(events, round, SessionEventType.BONUS_POINTS);
                if(bidsEvent == null || tricksEvent == null || bonusEvent == null) continue; // round not finished
                // The bonus phase is still open (not yet closed by finishRound), so the round
                // isn't finished unless finishRound is finishing it right now.
                if(bonusEvent == currentEvent && !includeCurrentRound) continue;

                Integer bid = teamValue(bidsEvent, team, TeamSessionEventType.BIDS);
                Integer tricksWon = teamValue(tricksEvent, team, TeamSessionEventType.TRICK_RESULTS);
                if(bid == null || tricksWon == null) continue;

                TeamSessionEventPayload.BonusPoints bonus = teamBonus(bonusEvent, team);
                total += scoreTeamRound(bid, tricksWon, roundCardCount(bidsEvent), bonus);
            }
            teamUtilityService.setScore(team, total);
        }
    }

    private RoundHistoryTeamResponse buildRoundTeamRow(
        Team team,
        int cardCount,
        SessionEvent bidsEvent,
        SessionEvent trickResultsEvent,
        SessionEvent bonusEvent
    ){
        Integer bid = teamValue(bidsEvent, team, TeamSessionEventType.BIDS);
        Integer tricksWon = trickResultsEvent == null ? null : teamValue(trickResultsEvent, team, TeamSessionEventType.TRICK_RESULTS);
        TeamSessionEventPayload.BonusPoints bonus = bonusEvent == null ? null : teamBonus(bonusEvent, team);

        // The round only contributes a score once it's fully entered (bids + tricks).
        long roundScore = (bid != null && tricksWon != null)
            ? scoreTeamRound(bid, tricksWon, cardCount, bonus)
            : 0;

        TeamBonusResponse bonusResponse = bonus == null ? null : new TeamBonusResponse(
            bonus.standardFourteens(),
            bonus.blackFourteen(),
            bonus.mermaidsByPirate(),
            bonus.piratesBySkullKing(),
            bonus.skullKingByMermaid(),
            bonus.loot()
        );

        return new RoundHistoryTeamResponse(
            team.getId(),
            team.getRoomUser() != null ? team.getRoomUser().getDisplayName() : null,
            bid,
            tricksWon,
            bonusResponse,
            roundScore
        );
    }

    private SessionEvent findRoundEvent(List<SessionEvent> events, int round, SessionEventType type){
        return events.stream()
            .filter(event -> event.getType().equals(type))
            .filter(event -> eventRound(event) == round)
            .reduce((first, second) -> second) // latest wins if somehow duplicated
            .orElse(null);
    }

    private int eventRound(SessionEvent event){
        return switch(event.getType()){
            case BIDS -> objectMapper.readValue(event.getPayload(), SessionEventPayload.Bids.class).round();
            case IN_PROGRESS -> objectMapper.readValue(event.getPayload(), SessionEventPayload.InProgress.class).round();
            case TRICK_RESULTS -> objectMapper.readValue(event.getPayload(), SessionEventPayload.TrickResults.class).round();
            case BONUS_POINTS -> objectMapper.readValue(event.getPayload(), SessionEventPayload.BonusPoints.class).round();
        };
    }

    // The phase event a submit writes to: the live phase, or (within PHASE_GRACE of the
    // transition) the phase that just closed. Never older phases. A player's save can leave
    // their device before the admin advances yet arrive after it; this keeps that tap.
    // A null phaseEventId is the legacy contract: the live phase only.
    private SessionEvent resolveSubmitTarget(Session session, SessionEventType expectedType, String phaseEventId, String wrongPhaseMessage){
        SessionEvent current = sessionEventService.getOrThrowCurrentEvent(session);
        if(phaseEventId == null || phaseEventId.equals(String.valueOf(current.getId()))){
            if(!current.getType().equals(expectedType)){
                throw new BadActionException(wrongPhaseMessage);
            }
            return current;
        }

        SessionEvent target = sessionEventService.findAllEvents(session).stream()
            .filter(event -> event.getId() != null && event.getId().toString().equals(phaseEventId))
            .findFirst()
            .orElseThrow(() -> new BadActionException(PHASE_MOVED_ON_MESSAGE));

        boolean withinGrace = !LocalDateTime.now().isAfter(current.getCreatedAt().plus(PHASE_GRACE));
        if(!target.getType().equals(expectedType)
            || target.getSequence() != current.getSequence() - 1
            || !withinGrace){
            throw new BadActionException(PHASE_MOVED_ON_MESSAGE);
        }
        return target;
    }

    @Transactional
    public SubmitResultResponse submitBid(String roomName, SubmitBidRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        RoomUser roomUser = roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);
        Team team = teamUtilityService.getOrThrowTeamById(request.getTeamId());

        throwIfUserCantSubmitForTeam(room, roomUser, team);

        // A late bid (within the grace window) only overwrites the server-prefilled 0 or the
        // team's earlier bid; nothing about the closed phase depends on the bid values.
        SessionEvent targetEvent = resolveSubmitTarget(session, SessionEventType.BIDS, request.getPhaseEventId(),
            "Bids can only be submitted during the bidding phase");

        SessionEventPayload.Bids bidsPhase = objectMapper.readValue(targetEvent.getPayload(), SessionEventPayload.Bids.class);
        if(request.getBid() < 0 || request.getBid() > bidsPhase.cardCount()){
            throw new BadActionException("Bid must be between 0 and " + bidsPhase.cardCount());
        }

        // CHECKED for every caller, the admin included: a save made against a value someone
        // has changed since is rejected (409) before anything is written or published.
        int version = teamSessionEventService.writeTeamSessionEvent(
            session,
            targetEvent,
            team,
            TeamSessionEventType.BIDS,
            new TeamSessionEventPayload.Bids(request.getBid()),
            WriteMode.CHECKED,
            request.getExpectedVersion());

        publishStateChanged(room, session);
        return new SubmitResultResponse(version);
    }

    @Transactional
    public SubmitResultResponse submitTrickResult(String roomName, SubmitTrickResultRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        RoomUser roomUser = roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);
        Team team = teamUtilityService.getOrThrowTeamById(request.getTeamId());

        throwIfUserCantSubmitForTeam(room, roomUser, team);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        SessionEvent targetEvent = resolveSubmitTarget(session, SessionEventType.TRICK_RESULTS, request.getPhaseEventId(),
            "Trick results can only be submitted during the trick results phase");
        boolean late = targetEvent != currentEvent;

        SessionEventPayload.TrickResults trickResultsPhase = objectMapper.readValue(targetEvent.getPayload(), SessionEventPayload.TrickResults.class);
        int cardCount = trickResultsPhase.cardCount();
        if(request.getTricksWon() < 0 || request.getTricksWon() > cardCount){
            throw new BadActionException("Tricks won must be between 0 and " + cardCount);
        }

        // Exclude this team's own existing value: a correction replaces it rather
        // than adding to the running total.
        // MIRRORED in the frontend: RoundDataContext.setTricks refuses admin taps past this cap; keep both in sync.
        int tricksByOthers = sumTricksWon(targetEvent) - teamTricksWon(targetEvent, team);
        if(tricksByOthers + request.getTricksWon() > cardCount){
            throw new BadActionException("Total tricks won cannot exceed the " + cardCount + " cards dealt this round");
        }

        // CHECKED for every caller (see submitBid).
        int version = teamSessionEventService.writeTeamSessionEvent(
            session,
            targetEvent,
            team,
            TeamSessionEventType.TRICK_RESULTS,
            new TeamSessionEventPayload.TrickResults(request.getTricksWon()),
            WriteMode.CHECKED,
            request.getExpectedVersion());

        // The admin could only close the phase with a valid trick total, so a late write must
        // keep it valid. Throwing rolls the upsert back.
        if(late && sumTricksWon(targetEvent) != expectedTrickTotal(trickResultsPhase)){
            throw new BadActionException(PHASE_MOVED_ON_MESSAGE);
        }

        publishStateChanged(room, session);
        return new SubmitResultResponse(version);
    }

    @Transactional
    public void startRound(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);

        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);

        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        if(!currentEvent.getType().equals(SessionEventType.BIDS)){
            throw new BadActionException("A round can only be started from the bidding phase");
        }

        // Default any team the admin left blank to a bid of 0, inside this transaction,
        // so advancing is one atomic request rather than a burst of client-side submits
        // racing the transition. The admin confirms the entered bids before advancing.
        prefillMissingValues(session, currentEvent, TeamSessionEventType.BIDS, new TeamSessionEventPayload.Bids(0));

        int submittedBids = teamSessionEventRepository.countBySessionEvent(currentEvent);
        if(submittedBids < session.getTeams().size()){
            throw new BadActionException("All teams must submit their bids before the round can start");
        }

        SessionEventPayload.Bids bidsPhase = objectMapper.readValue(currentEvent.getPayload(), SessionEventPayload.Bids.class);
        sessionEventService.createSessionEvent(
            session,
            SessionEventType.IN_PROGRESS,
            new SessionEventPayload.InProgress(bidsPhase.round(), bidsPhase.cardCount(), bidsPhase.startingTeamId()));

        publishStateChanged(room, session);
    }

    @Transactional
    public void startTrickResults(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);

        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);

        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        if(!currentEvent.getType().equals(SessionEventType.IN_PROGRESS)){
            throw new BadActionException("Trick results can only be entered while a round is in progress");
        }

        SessionEventPayload.InProgress inProgressPhase = objectMapper.readValue(currentEvent.getPayload(), SessionEventPayload.InProgress.class);
        sessionEventService.createSessionEvent(
            session,
            SessionEventType.TRICK_RESULTS,
            new SessionEventPayload.TrickResults(inProgressPhase.round(), inProgressPhase.cardCount(), inProgressPhase.startingTeamId(), false));

        publishStateChanged(room, session);
    }

    @Transactional
    public void startBonusPoints(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);

        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);

        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        if(!currentEvent.getType().equals(SessionEventType.TRICK_RESULTS)){
            throw new BadActionException("Bonus points can only be entered from the trick results phase");
        }

        // Default any team left blank to 0 tricks (see startRound). Zeroes don't change
        // the total, so the trick-total check below still gates the transition exactly
        // as before — this only saves the client from submitting the zeroes itself.
        prefillMissingValues(session, currentEvent, TeamSessionEventType.TRICK_RESULTS, new TeamSessionEventPayload.TrickResults(0));

        int submittedResults = teamSessionEventRepository.countBySessionEvent(currentEvent);
        if(submittedResults < session.getTeams().size()){
            throw new BadActionException("All teams must submit their tricks won before continuing");
        }

        SessionEventPayload.TrickResults trickResultsPhase = objectMapper.readValue(currentEvent.getPayload(), SessionEventPayload.TrickResults.class);
        int expected = expectedTrickTotal(trickResultsPhase);
        int totalTricks = sumTricksWon(currentEvent);
        if(totalTricks != expected){
            throw new BadActionException("Total tricks won (" + totalTricks + ") must equal " + expected + trickTotalReason(trickResultsPhase));
        }

        sessionEventService.createSessionEvent(
            session,
            SessionEventType.BONUS_POINTS,
            new SessionEventPayload.BonusPoints(trickResultsPhase.round(), trickResultsPhase.cardCount(), trickResultsPhase.startingTeamId()));

        publishStateChanged(room, session);
    }

    @Transactional
    public SubmitResultResponse submitBonusPoints(String roomName, SubmitBonusPointsRequest request, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);
        RoomUser roomUser = roomsUtilityService.getOrThrowRoomUserByUserAndRoom(user, room);
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);
        Team team = teamUtilityService.getOrThrowTeamById(request.getTeamId());

        throwIfUserCantSubmitForTeam(room, roomUser, team);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        SessionEvent targetEvent = resolveSubmitTarget(session, SessionEventType.BONUS_POINTS, request.getPhaseEventId(),
            "Bonus points can only be submitted during the bonus points phase");
        boolean late = targetEvent != currentEvent;

        validateBonusRanges(request);

        // Bonuses require making the bid: a missed bid earns nothing. A made zero bid
        // took no tricks, so it captured no cards — but it can still earn Loot.
        // Evaluated against the target's own round: for a late write the latest BIDS event
        // already belongs to the next round.
        List<SessionEvent> events = sessionEventService.findAllEvents(session);
        int round = eventRound(targetEvent);
        BonusEligibility eligibility = roundBonusEligibility(
            findRoundEvent(events, round, SessionEventType.BIDS),
            findRoundEvent(events, round, SessionEventType.TRICK_RESULTS),
            team.getId().toString());
        if(eligibility == BonusEligibility.NONE && hasAnyBonus(request)){
            throw new BadActionException("This team can't earn bonus points — they must make a bid of one or more");
        }
        if(eligibility == BonusEligibility.LOOT_ONLY && hasNonLootBonus(request)){
            throw new BadActionException("A zero bid can only earn Loot bonus points");
        }

        // CHECKED for every caller (see submitBid).
        int version = teamSessionEventService.writeTeamSessionEvent(
            session,
            targetEvent,
            team,
            TeamSessionEventType.BONUS_POINTS,
            new TeamSessionEventPayload.BonusPoints(
                request.getStandardFourteens(),
                request.getBlackFourteen(),
                request.getMermaidsByPirate(),
                request.getPiratesBySkullKing(),
                request.getSkullKingByMermaid(),
                request.getLoot()),
            WriteMode.CHECKED,
            request.getExpectedVersion());

        if(late){
            // finishRound already validated this round; a late write must keep it valid
            // (throwing rolls the upsert back), and the round is scored, so rescore it.
            validateLootTotals(targetEvent, session.getTeams().size());
            validateBonusTotals(targetEvent);
            recomputeScores(session, false);
        }

        publishStateChanged(room, session);
        return new SubmitResultResponse(version);
    }

    @Transactional
    public void finishRound(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);

        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);

        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        if(!currentEvent.getType().equals(SessionEventType.BONUS_POINTS)){
            throw new BadActionException("A round can only be finished from the bonus points phase");
        }

        // Users that didn't submit bonus points get treated with 0 bonus points 
        prefillMissingValues(session, currentEvent, TeamSessionEventType.BONUS_POINTS,
            new TeamSessionEventPayload.BonusPoints(0, false, 0, 0, false, 0));

        // Only fails if the prefill above somehow didn't write a row for every team.
        int submittedBonuses = teamSessionEventRepository.countBySessionEvent(currentEvent);
        if(submittedBonuses < session.getTeams().size()){
            throw new BadActionException("All teams must have their bonus points recorded before finishing the round");
        }

        validateLootTotals(currentEvent, session.getTeams().size());
        validateBonusTotals(currentEvent);

        SessionEventPayload.BonusPoints bonusPhase = objectMapper.readValue(currentEvent.getPayload(), SessionEventPayload.BonusPoints.class);

        recomputeScores(session, true);

        if(bonusPhase.round() >= MAX_ROUNDS){
            completeSession(session, room);
            return;
        }

        int nextRound = bonusPhase.round() + 1;
        String nextStartingTeamId = nextRoundStartingTeamId(session, bonusPhase.startingTeamId());
        sessionEventService.createSessionEvent(
            session,
            SessionEventType.BIDS,
            new SessionEventPayload.Bids(nextRound, cardCountForRound(session, nextRound), nextStartingTeamId));

        publishStateChanged(room, session);
    }

    // Discards everything entered for the CURRENT round and restarts it at BIDS with the same
    // round number, card count and leader: for a misdeal that was played through. Finished
    // rounds can't be reset (they're corrected via the corrections endpoints instead).
    @Transactional
    public void resetRound(String roomName, Authentication authentication){
        User user = userService.getAuthenticatedUser(authentication);
        Room room = roomsUtilityService.getRoomByName(roomName);

        roomsUtilityService.throwIfUserIsNotRoomAdmin(room, user);

        // In-progress sessions only, so a completed game's last round can't be reset.
        Session session = sessionUtilitysService.getOrThrowSessionByRoom(room);

        SessionEvent currentEvent = sessionEventService.getOrThrowCurrentEvent(session);
        int round = eventRound(currentEvent);

        List<SessionEvent> events = sessionEventService.findAllEvents(session);
        List<SessionEvent> roundEvents = events.stream()
            .filter(event -> eventRound(event) == round)
            .toList();

        // The round's BIDS event carries the card count and leader to restart with. Taking
        // them from it (rather than recomputing) keeps the restarted round identical.
        SessionEvent bidsEvent = findRoundEvent(events, round, SessionEventType.BIDS);
        if(bidsEvent == null){
            throw new BadActionException("The current round has no bidding phase to reset to");
        }
        SessionEventPayload.Bids bidsPhase = objectMapper.readValue(bidsEvent.getPayload(), SessionEventPayload.Bids.class);

        // Flushed inside deleteEvents, so the new event's max(sequence)+1 continues from the
        // previous round's last event and ordering stays correct.
        sessionEventService.deleteEvents(roundEvents);
        sessionEventService.createSessionEvent(
            session,
            SessionEventType.BIDS,
            new SessionEventPayload.Bids(round, bidsPhase.cardCount(), bidsPhase.startingTeamId()));

        // The current round was never scored (only finished rounds are), so this is defensive.
        recomputeScores(session, false);

        publishStateChanged(room, session);
    }

    private void completeSession(Session session, Room room){
        sessionUtilitysService.completeSession(session);
        roomsUtilityService.changeRoomStatus(room, RoomStatus.COMPLETED);
        // The session is no longer IN_PROGRESS, so we broadcast a room update
        // (clients switch to the final scoreboard) rather than a game-state update.
        eventPublisher.publishEvent(new RoomUpdatedEvent(room.getName()));
    }

    private long scoreTeamRound(int bid, int tricksWon, int cardCount, TeamSessionEventPayload.BonusPoints bonus){
        boolean madeBid = bid == tricksWon;

        if(bid == 0){
            // A made zero bid scores 10 per card dealt, plus Loot (the only bonus a zero bid can
            // earn: a Loot alliance doesn't require winning a trick). Missed: −10 per card.
            // Only loot is added even if other fields are stored, as older data may hold leftovers.
            if(!madeBid) return -10L * cardCount;
            return 10L * cardCount + (bonus == null ? 0 : bonus.loot() * 20L);
        }

        if(!madeBid){
            return -10L * Math.abs(bid - tricksWon);
        }

        // Made a positive bid: 20 per trick plus any bonuses earned.
        return 20L * bid + bonusValue(bonus);
    }

    private long bonusValue(TeamSessionEventPayload.BonusPoints bonus){
        if(bonus == null) return 0;
        return bonus.standardFourteens() * 10L
            + (bonus.blackFourteen() ? 20L : 0L)
            + bonus.mermaidsByPirate() * 20L
            + bonus.piratesBySkullKing() * 30L
            + (bonus.skullKingByMermaid() ? 40L : 0L)
            + bonus.loot() * 20L;
    }

    private TeamSessionEventPayload.BonusPoints teamBonus(SessionEvent bonusEvent, Team team){
        return teamSessionEventRepository.findBySessionEventOrderBySequenceAsc(bonusEvent).stream()
            .filter(event -> event.getType().equals(TeamSessionEventType.BONUS_POINTS))
            .filter(event -> event.getTeam().getId().equals(team.getId()))
            .map(event -> objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.BonusPoints.class))
            .findFirst()
            .orElse(null);
    }

    private void validateBonusRanges(SubmitBonusPointsRequest request){
        if(request.getStandardFourteens() < 0 || request.getStandardFourteens() > 3){
            throw new BadActionException("Standard 14s captured must be between 0 and 3");
        }
        if(request.getMermaidsByPirate() < 0 || request.getMermaidsByPirate() > 2){
            throw new BadActionException("Mermaids captured by a pirate must be between 0 and 2");
        }
        if(request.getPiratesBySkullKing() < 0 || request.getPiratesBySkullKing() > 5){
            throw new BadActionException("Pirates captured by the Skull King must be between 0 and 5");
        }
        if(request.getLoot() < 0 || request.getLoot() > 2){
            throw new BadActionException("Loot per team must be between 0 and 2");
        }
    }

    private boolean hasAnyBonus(SubmitBonusPointsRequest request){
        return request.getStandardFourteens() > 0
            || request.getBlackFourteen()
            || request.getMermaidsByPirate() > 0
            || request.getPiratesBySkullKing() > 0
            || request.getSkullKingByMermaid()
            || request.getLoot() > 0;
    }

    // Everything except Loot: the capture bonuses, which need a won trick.
    private boolean hasNonLootBonus(SubmitBonusPointsRequest request){
        return request.getStandardFourteens() > 0
            || request.getBlackFourteen()
            || request.getMermaidsByPirate() > 0
            || request.getPiratesBySkullKing() > 0
            || request.getSkullKingByMermaid();
    }

    // Each bonus source is a fixed set of unique cards in the deck, so the totals
    // captured across ALL teams in a single round can't exceed what exists: three
    // coloured 14s, one black 14, two mermaids, five pirates, one Skull King. The
    // per-team ranges guard each entry; this guards the round-wide sum.
    private void validateBonusCardLimits(int standardFourteens, int blackFourteens,
            int mermaidsByPirate, int piratesBySkullKing, int skullKingsByMermaid){
        if(standardFourteens > 3){
            throw new BadActionException("Only three standard 14s exist, so at most three can be captured in a round");
        }
        if(blackFourteens > 1){
            throw new BadActionException("There is only one black 14, so only one team can capture it");
        }
        if(mermaidsByPirate > 2){
            throw new BadActionException("There are only two mermaids to be captured by a pirate");
        }
        if(piratesBySkullKing > 5){
            throw new BadActionException("There are only five pirates to be captured by the Skull King");
        }
        if(skullKingsByMermaid > 1){
            throw new BadActionException("There is only one Skull King, so only one team can capture it with a mermaid");
        }
    }

    private void validateBonusTotals(SessionEvent bonusEvent){
        List<TeamSessionEventPayload.BonusPoints> bonuses = teamSessionEventRepository.findBySessionEventOrderBySequenceAsc(bonusEvent).stream()
            .filter(event -> event.getType().equals(TeamSessionEventType.BONUS_POINTS))
            .map(event -> objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.BonusPoints.class))
            .toList();

        validateBonusCardLimits(
            bonuses.stream().mapToInt(TeamSessionEventPayload.BonusPoints::standardFourteens).sum(),
            (int) bonuses.stream().filter(TeamSessionEventPayload.BonusPoints::blackFourteen).count(),
            bonuses.stream().mapToInt(TeamSessionEventPayload.BonusPoints::mermaidsByPirate).sum(),
            bonuses.stream().mapToInt(TeamSessionEventPayload.BonusPoints::piratesBySkullKing).sum(),
            (int) bonuses.stream().filter(TeamSessionEventPayload.BonusPoints::skullKingByMermaid).count());
    }

    private void validateLootTotals(SessionEvent bonusEvent, int teamCount){
        List<Integer> loots = teamSessionEventRepository.findBySessionEventOrderBySequenceAsc(bonusEvent).stream()
            .filter(event -> event.getType().equals(TeamSessionEventType.BONUS_POINTS))
            .map(event -> objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.BonusPoints.class).loot())
            .toList();

        validateLoot(loots.stream().mapToInt(Integer::intValue).sum(),
                     loots.stream().mapToInt(Integer::intValue).max().orElse(0));
    }

    // Every loot alliance pays exactly two teams, so credits come in pairs: the
    // total must be even, at most 4 (two loot cards), and pairable (no team can
    // hold more credits than there are alliances).
    private void validateLoot(int total, int max){
        if(total % 2 != 0){
            throw new BadActionException("Loot coins must total an even number — every alliance pays two teams");
        }
        if(total > 4){
            throw new BadActionException("There are only two Loot cards, so at most 4 loot coins can be awarded");
        }
        if(total > 0 && max > total / 2){
            throw new BadActionException("Loot coins can't be paired — a team holds more coins than there are alliances");
        }
    }

    private void validateBonusRange(CorrectBonusRequest.TeamBonusValue tv){
        if(tv.getStandardFourteens() < 0 || tv.getStandardFourteens() > 3){
            throw new BadActionException("Standard 14s captured must be between 0 and 3");
        }
        if(tv.getMermaidsByPirate() < 0 || tv.getMermaidsByPirate() > 2){
            throw new BadActionException("Mermaids captured by a pirate must be between 0 and 2");
        }
        if(tv.getPiratesBySkullKing() < 0 || tv.getPiratesBySkullKing() > 5){
            throw new BadActionException("Pirates captured by the Skull King must be between 0 and 5");
        }
        if(tv.getLoot() < 0 || tv.getLoot() > 2){
            throw new BadActionException("Loot per team must be between 0 and 2");
        }
    }

    private boolean bonusHasAny(CorrectBonusRequest.TeamBonusValue tv){
        return tv.getStandardFourteens() > 0 || tv.getBlackFourteen() || tv.getMermaidsByPirate() > 0
            || tv.getPiratesBySkullKing() > 0 || tv.getSkullKingByMermaid() || tv.getLoot() > 0;
    }

    // Everything except Loot: the capture bonuses, which need a won trick.
    private boolean bonusHasNonLoot(CorrectBonusRequest.TeamBonusValue tv){
        return tv.getStandardFourteens() > 0 || tv.getBlackFourteen() || tv.getMermaidsByPirate() > 0
            || tv.getPiratesBySkullKing() > 0 || tv.getSkullKingByMermaid();
    }

    // Writes `payload` for every team with no value yet on this phase event. Teams
    // that already submitted are left untouched, so a real entry is never overwritten.
    // PREFILL writes at version 0 without bumping, so a late grace-window save made against
    // "no value yet" (expectedVersion 0) still matches.
    private void prefillMissingValues(
        Session session,
        SessionEvent phaseEvent,
        TeamSessionEventType type,
        TeamSessionEventPayload payload
    ){
        for(Team team : session.getTeams()){
            if(teamSessionEventRepository.findBySessionEventAndTeam(phaseEvent, team).isPresent()) continue;
            teamSessionEventService.writeTeamSessionEvent(session, phaseEvent, team, type, payload, WriteMode.PREFILL, null);
        }
    }

    private Integer teamValue(SessionEvent sessionEvent, Team team, TeamSessionEventType type){
        return teamValueById(sessionEvent, team.getId().toString(), type);
    }

    private Integer teamValueById(SessionEvent sessionEvent, String teamId, TeamSessionEventType type){
        return teamSessionEventRepository.findBySessionEventOrderBySequenceAsc(sessionEvent).stream()
            .filter(event -> event.getType().equals(type))
            .filter(event -> event.getTeam().getId().toString().equals(teamId))
            .map(event -> type.equals(TeamSessionEventType.BIDS)
                ? objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.Bids.class).bid()
                : objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.TrickResults.class).tricksWon())
            .findFirst()
            .orElse(null);
    }

    private int sumTricksWon(SessionEvent trickResultsEvent){
        return teamSessionEventRepository.findBySessionEventOrderBySequenceAsc(trickResultsEvent).stream()
            .filter(event -> event.getType().equals(TeamSessionEventType.TRICK_RESULTS))
            .mapToInt(event -> objectMapper.readValue(event.getPayload(), TeamSessionEventPayload.TrickResults.class).tricksWon())
            .sum();
    }

    private int teamTricksWon(SessionEvent trickResultsEvent, Team team){
        Integer value = teamValue(trickResultsEvent, team, TeamSessionEventType.TRICK_RESULTS);
        return value == null ? 0 : value;
    }

    // A Kraken destroys one trick (won by nobody), so the teams' tricks must sum to
    // one fewer than the cards dealt.
    // MIRRORED in the frontend: frontend/react/src/types/skull-king.ts expectedTrickTotal
    // (gates the tricks-phase Continue button). Keep both in sync.
    private int expectedTrickTotal(SessionEventPayload.TrickResults phase){
        return phase.cardCount() - (phase.krakenPlayed() ? 1 : 0);
    }

    private String trickTotalReason(SessionEventPayload.TrickResults phase){
        return phase.krakenPlayed()
            ? " (" + phase.cardCount() + " cards − 1 Kraken trick)"
            : " — the " + phase.cardCount() + " cards dealt this round";
    }

    private void publishStateChanged(Room room, Session session){
        eventPublisher.publishEvent(new SkullKingStateChangedEvent(room.getName(), session.getId()));
    }

    private void throwIfUserCantSubmitForTeam(Room room, RoomUser roomUser, Team team){
        // The admin is the room authority and may submit for any team (they act as
        // the fallback when advancing a phase, regardless of tracking mode). Other
        // players may only submit for their own team.
        if(roomUser.getRole().equals(RoomUserRoles.ADMIN)){
            return;
        }

        if(roomUser.getTeam() == null || !roomUser.getTeam().getId().equals(team.getId())){
            throw new UnauthorizedException("You can only submit events for your own team");
        }
    }
}
