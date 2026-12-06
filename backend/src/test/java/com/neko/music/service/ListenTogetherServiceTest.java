package com.neko.music.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListenTogetherServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-14T00:00:00Z"), ZoneOffset.UTC);

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final class MemoryTickets implements ListenTogetherService.TicketStore {
        private final Map<String, String> values = new ConcurrentHashMap<>();

        @Override
        public boolean putIfAbsent(String key, String value, int ttlSeconds) {
            return values.putIfAbsent(key, value) == null;
        }

        @Override
        public String take(String key) {
            return values.remove(key);
        }
    }

    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        private RunnableScheduledFuture<?> endTask;
        private Runnable purgeTask;

        private ManualScheduler() {
            super(1);
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            // 用测试时钟推进曲终，不等待真实时间。
            endTask = (RunnableScheduledFuture<?>) super.schedule(command, 1, TimeUnit.DAYS);
            return endTask;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            purgeTask = command;
            return super.scheduleAtFixedRate(command, 1, 1, TimeUnit.DAYS);
        }

        void purgeRooms() {
            purgeTask.run();
        }

        void finishTrack(MutableClock clock) {
            clock.advanceSeconds(180);
            endTask.run();
        }
    }

    private static final class Client implements ListenTogetherService.ClientConnection {
        private final String id;
        private final int userId;
        private final List<String> messages = new ArrayList<>();

        private Client(String id, int userId) {
            this.id = id;
            this.userId = userId;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public int userId() {
            return userId;
        }

        @Override
        public void send(String json) {
            messages.add(json);
        }

        @Override
        public void close(String messageKey) {
        }
    }

    private static ListenTogetherService newService(MemoryTickets tickets) {
        return newService(tickets, CLOCK);
    }

    private static ListenTogetherService newService(MemoryTickets tickets, Clock clock) {
        return newService(tickets, clock, null);
    }

    private static ListenTogetherService newService(
            MemoryTickets tickets, Clock clock, ManualScheduler scheduler) {
        ObjectMapper mapper = new ObjectMapper();
        return new ListenTogetherService(
                tickets,
                id -> Optional.of(new ListenTogetherService.Track(
                        id, "Track " + id, "Artist", "Album", 180, "hq")),
                id -> "用户" + id,
                mapper,
                clock,
                scheduler,
                false);
    }

    @Test
    void roomIsEmptyAndCapsAtTenUniqueUsers() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        ListenTogetherService.JoinResult first = service.joinRoom(token, 1);
        assertTrue(((List<?>) first.snapshot().get("members")).size() == 1);
        assertTrue(((List<?>) ((Map<?, ?>) first.snapshot().get("playlist")).get("items")).isEmpty());

        for (int userId = 2; userId <= ListenTogetherService.MAX_MEMBERS_PER_ROOM; userId++) {
            service.joinRoom(token, userId);
        }
        ListenTogetherService.ListenTogetherException full = assertThrows(
                ListenTogetherService.ListenTogetherException.class,
                () -> service.joinRoom(token, 11));
        assertEquals(409, full.status());
        assertEquals("room_full", full.code());

        // 已在房间内的用户重连不占新名额。
        assertNotNull(service.joinRoom(token, 1).ticket());
    }

    @Test
    void anyMemberCanAddAndControlPlayback() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        service.joinRoom(token, 2);

        Client client = new Client("c1", 2);
        service.attach(token, 2, client);
        ObjectMapper mapper = new ObjectMapper();
        service.handleControl(token, 2, mapper.readTree("""
                {"type":"control","action":"playlist.add","opId":"add-1","trackId":42}
                """));

        Map<String, Object> snapshot = service.currentSnapshot(token, 1);
        Map<?, ?> playlist = (Map<?, ?>) snapshot.get("playlist");
        List<?> items = (List<?>) playlist.get("items");
        assertEquals(1, items.size());
        String entryId = String.valueOf(((Map<?, ?>) items.get(0)).get("entryId"));

        service.handleControl(token, 2, mapper.readTree("""
                {"type":"control","action":"playback.play","opId":"play-1","entryId":"%s"}
                """.formatted(entryId)));
        Map<?, ?> playback = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        assertEquals(true, playback.get("playing"));
        assertEquals(entryId, playback.get("currentEntryId"));
    }

    @Test
    void removingCurrentItemAdvancesToTheNextItem() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        ObjectMapper mapper = new ObjectMapper();
        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.add","opId":"add-1","trackId":1}
                """));
        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.add","opId":"add-2","trackId":2}
                """));

        Map<?, ?> playlist = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        List<?> items = (List<?>) playlist.get("items");
        String firstEntry = String.valueOf(((Map<?, ?>) items.get(0)).get("entryId"));
        String secondEntry = String.valueOf(((Map<?, ?>) items.get(1)).get("entryId"));

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.remove","opId":"remove-1","entryId":"%s",
                 "playlistRevision":%d}
                """.formatted(firstEntry, ((Number) playlist.get("revision")).longValue())));

        Map<?, ?> after = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        assertEquals(secondEntry, after.get("currentEntryId"));
    }

    @Test
    void websocketTicketIsConsumedOnce() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        String ticket = service.joinRoom(token, 1).ticket();

        ListenTogetherService.TicketIdentity identity = service.consumeTicket(ticket);
        assertEquals(token, identity.roomToken());
        assertEquals(1, identity.userId());

        ListenTogetherService.ListenTogetherException reused = assertThrows(
                ListenTogetherService.ListenTogetherException.class,
                () -> service.consumeTicket(ticket));
        assertEquals("invalid_ticket", reused.code());
    }

    @Test
    void snapshotAnchorDoesNotDoubleCountElapsedTime() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-14T00:00:00Z"));
        ListenTogetherService service = newService(new MemoryTickets(), clock);
        String token = service.createRoom(1);
        ObjectMapper mapper = new ObjectMapper();
        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.add","opId":"add-1","trackId":1}
                """));
        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playback.play","opId":"play-1"}
                """));

        clock.advanceSeconds(10);
        Map<?, ?> playback = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        long positionMs = ((Number) playback.get("positionMs")).longValue();
        long effectiveAt = ((Number) playback.get("effectiveAt")).longValue();
        long serverNow = clock.millis();

        assertEquals(10_000L, positionMs);
        assertEquals(serverNow, effectiveAt);
        assertEquals(10_000L, positionMs + (serverNow - effectiveAt));
    }

    @Test
    void roomScopedPlayListAndPlayNextStayServerAuthoritative() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        ObjectMapper mapper = new ObjectMapper();

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.playList","opId":"list-1",
                 "trackIds":[11,12,13],"startIndex":1}
                """));
        Map<?, ?> playlist = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        List<?> items = (List<?>) playlist.get("items");
        assertEquals(3, items.size());
        ListenTogetherService.Track selectedTrack =
                (ListenTogetherService.Track) ((Map<?, ?>) items.get(1)).get("track");
        assertEquals("Track 12", selectedTrack.title());

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.addNext","opId":"next-1","trackId":99}
                """));
        Map<?, ?> after = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        List<?> afterItems = (List<?>) after.get("items");
        assertEquals(4, afterItems.size());
        ListenTogetherService.Track queuedNext =
                (ListenTogetherService.Track) ((Map<?, ?>) afterItems.get(2)).get("track");
        assertEquals("Track 99", queuedNext.title());

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playback.playTrack","opId":"track-1","trackId":77}
                """));
        Map<?, ?> playback = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        assertEquals(true, playback.get("playing"));
        Map<?, ?> finalPlaylist = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        assertEquals(5, ((List<?>) finalPlaylist.get("items")).size());
    }

    @Test
    void sameTrackCannotBeAddedTwiceAndPlayListIsDeduplicated() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        ObjectMapper mapper = new ObjectMapper();

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.add","opId":"add-a","trackId":55}
                """));
        ListenTogetherService.ListenTogetherException duplicate = assertThrows(
                ListenTogetherService.ListenTogetherException.class,
                () -> service.handleControl(token, 1, mapper.readTree("""
                        {"type":"control","action":"playlist.add","opId":"add-b","trackId":55}
                        """)));
        assertEquals("duplicate_track", duplicate.code());

        service.handleControl(token, 1, mapper.readTree("""
                {"type":"control","action":"playlist.playList","opId":"list-a",
                 "trackIds":[55,56,55,57,56],"startIndex":3}
                """));
        Map<?, ?> playlist = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        List<?> items = (List<?>) playlist.get("items");
        assertEquals(3, items.size());
        ListenTogetherService.Track selected =
                (ListenTogetherService.Track) ((Map<?, ?>) items.get(2)).get("track");
        assertEquals("Track 57", selected.title());
    }

    @Test
    void playNextMovesExistingTrackAndPreservesCurrentPlayback() throws Exception {
        MutableClock clock = new MutableClock(CLOCK.instant());
        ListenTogetherService service = newService(new MemoryTickets(), clock);
        String token = service.createRoom(1);
        service.joinRoom(token, 2);
        ObjectMapper mapper = new ObjectMapper();
        service.handleControl(token, 1, mapper.readTree("""
                {"action":"playlist.playList","opId":"list","trackIds":[1,2,3]}
                """));
        Map<?, ?> current = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        List<String> original = playlistEntryIds(service, token);

        clock.advanceSeconds(10);
        service.handleControl(token, 2, mapper.readTree("""
                {"action":"playlist.addNext","opId":"next","trackId":3}
                """));

        assertEquals(List.of(original.get(0), original.get(2), original.get(1)),
                playlistEntryIds(service, token));
        Map<?, ?> after = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
        assertEquals(current.get("currentEntryId"), after.get("currentEntryId"));
        assertEquals(10_000L, after.get("positionMs"));
        assertEquals(true, after.get("playing"));
    }

    @Test
    void queuedNextTakesPriorityAtTrackEndWithoutChangingRepeatMode() throws Exception {
        MutableClock clock = new MutableClock(CLOCK.instant());
        try (ManualScheduler scheduler = new ManualScheduler();
             ListenTogetherService service = newService(new MemoryTickets(), clock, scheduler)) {
            String token = service.createRoom(1);
            ObjectMapper mapper = new ObjectMapper();
            service.handleControl(token, 1, mapper.readTree("""
                    {"action":"playlist.playList","opId":"list","trackIds":[1,2]}
                    """));
            service.handleControl(token, 1, mapper.readTree("""
                    {"action":"playlist.mode","opId":"mode","mode":"single_repeat"}
                    """));
            service.handleControl(token, 1, mapper.readTree("""
                    {"action":"playlist.addNext","opId":"next","trackId":3}
                    """));
            service.handleControl(token, 1, mapper.readTree("""
                    {"action":"playlist.add","opId":"add","trackId":4}
                    """));
            String expected = playlistEntryIds(service, token).get(1);

            scheduler.finishTrack(clock);
            Map<?, ?> after = (Map<?, ?>) service.currentSnapshot(token, 1).get("playback");
            assertEquals(expected, after.get("currentEntryId"));
            assertEquals("single_repeat", after.get("repeatMode"));

            service.handleControl(token, 1, mapper.readTree("""
                    {"action":"playback.next","opId":"step"}
                    """));
            assertEquals(playlistEntryIds(service, token).get(2),
                    ((Map<?, ?>) service.currentSnapshot(token, 1).get("playback")).get("currentEntryId"));
        }
    }

    @Test
    void manualNextConsumesQueuedReplayOfCurrentTrackOnlyOnce() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        ObjectMapper mapper = new ObjectMapper();
        service.handleControl(token, 1, mapper.readTree("""
                {"action":"playlist.playList","opId":"list","trackIds":[1,2]}
                """));
        List<String> original = playlistEntryIds(service, token);
        service.handleControl(token, 1, mapper.readTree("""
                {"action":"playlist.addNext","opId":"queue","trackId":1}
                """));
        assertEquals(original, playlistEntryIds(service, token));

        service.handleControl(token, 1, mapper.readTree("""
                {"action":"playback.next","opId":"step-1"}
                """));
        assertEquals(original.get(0),
                ((Map<?, ?>) service.currentSnapshot(token, 1).get("playback")).get("currentEntryId"));
        service.handleControl(token, 1, mapper.readTree("""
                {"action":"playback.next","opId":"step-2"}
                """));
        assertEquals(original.get(1),
                ((Map<?, ?>) service.currentSnapshot(token, 1).get("playback")).get("currentEntryId"));
    }

    @Test
    void lastSocketDisconnectionKeepsQueueAfterOfflineMembersArePurged() throws Exception {
        MutableClock clock = new MutableClock(CLOCK.instant());
        try (ManualScheduler scheduler = new ManualScheduler();
             ListenTogetherService service = newService(new MemoryTickets(), clock, scheduler)) {
            String token = service.createRoom(1);
            service.joinRoom(token, 2);
            service.attach(token, 1, new Client("owner", 1));
            service.attach(token, 2, new Client("member", 2));
            service.handleControl(token, 1, new ObjectMapper().readTree("""
                    {"action":"playlist.add","opId":"add","trackId":123}
                    """));
            List<String> originalQueue = playlistEntryIds(service, token);

            service.detach(token, 1, "owner");
            clock.advanceSeconds(1800);
            scheduler.purgeRooms();
            service.currentSnapshot(token, 2);

            service.detach(token, 2, "member");
            clock.advanceSeconds(1799);
            scheduler.purgeRooms();
            var rejoined = service.joinRoom(token, 1);
            assertEquals(1, rejoined.snapshot().get("ownerUserId"));
            assertEquals(originalQueue, playlistEntryIds(service, token));
            service.attach(token, 1, new Client("rejoined", 1));
            clock.advanceSeconds(1800);
            scheduler.purgeRooms();
            assertEquals(originalQueue, playlistEntryIds(service, token));
        }
    }

    @Test
    void joiningWithoutOpeningSocketDoesNotExtendOfflineDeadline() throws Exception {
        MutableClock clock = new MutableClock(CLOCK.instant());
        ListenTogetherService service = newService(new MemoryTickets(), clock);
        String token = service.createRoom(1);
        service.attach(token, 1, new Client("owner", 1));
        service.detach(token, 1, "owner");
        clock.advanceSeconds(1799);
        assertNotNull(service.joinRoom(token, 1).ticket());
        clock.advanceSeconds(1);
        var expired = assertThrows(ListenTogetherService.ListenTogetherException.class,
                () -> service.attach(token, 1, new Client("late", 1)));
        assertEquals(404, expired.status());
        assertEquals("room_not_found", expired.code());
    }

    @Test
    void lastExplicitLeaveKeepsRoomButOwnerClosingDestroysIt() throws Exception {
        ListenTogetherService service = newService(new MemoryTickets());
        String token = service.createRoom(1);
        service.attach(token, 1, new Client("owner", 1));
        service.leaveRoom(token, 1);
        var rejoined = service.joinRoom(token, 2);
        assertEquals(2, rejoined.snapshot().get("ownerUserId"));
        service.closeRoom(token, 2);
        var closed = assertThrows(ListenTogetherService.ListenTogetherException.class,
                () -> service.joinRoom(token, 1));
        assertEquals(404, closed.status());
    }

    private static List<String> playlistEntryIds(ListenTogetherService service, String token) throws Exception {
        Map<?, ?> playlist = (Map<?, ?>) service.currentSnapshot(token, 1).get("playlist");
        return ((List<?>) playlist.get("items")).stream()
                .map(item -> (String) ((Map<?, ?>) item).get("entryId"))
                .toList();
    }
}
