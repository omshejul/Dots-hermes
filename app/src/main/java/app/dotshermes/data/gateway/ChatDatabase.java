package app.dotshermes.data.gateway;

import androidx.annotation.NonNull;
import androidx.room.*;
import java.util.List;

/** Room owns the on-device history and the separately retained, ordered delivery queue. */
@Database(entities = {ChatDatabase.Event.class, ChatDatabase.Pending.class, ChatDatabase.Media.class,
        ChatDatabase.Reaction.class}, version = 2, exportSchema = false)
public abstract class ChatDatabase extends RoomDatabase {
    @Entity(primaryKeys = {"account", "seq"}, indices = {
        @Index({"account", "chat", "seq"}), @Index({"account", "eventId"})
    })
    public static class Event {
        @NonNull public String account, chat, eventId, json;
        public long seq;

        public Event(@NonNull String account, @NonNull String chat, long seq, @NonNull String eventId, @NonNull String json) {
            this.account = account;
            this.chat = chat;
            this.seq = seq;
            this.eventId = eventId;
            this.json = json;
        }
    }

    @Entity(indices = {@Index(value = {"account", "client"}, unique = true)})
    public static class Pending {
        @PrimaryKey(autoGenerate = true) public long position;
        @NonNull public String account, chat, client, json;
        public String failure;

        public Pending(@NonNull String account, @NonNull String chat, @NonNull String client, @NonNull String json) {
            this.account = account;
            this.chat = chat;
            this.client = client;
            this.json = json;
        }
    }

    // One desired user reaction per target. A null emoji is a pending removal.
    @Entity(primaryKeys = {"account", "chat", "target"})
    public static class Reaction {
        @NonNull public String account, chat, target, client;
        public String emoji;

        public Reaction(@NonNull String account, @NonNull String chat, @NonNull String target,
                        @NonNull String client, String emoji) {
            this.account = account;
            this.chat = chat;
            this.target = target;
            this.client = client;
            this.emoji = emoji;
        }
    }

    // Only paths from our own queued imports, never paths supplied by a gateway.
    @Entity(primaryKeys = {"account", "seq"})
    public static class Media {
        @NonNull public String account, chat, path;
        public long seq;

        public Media(@NonNull String account, @NonNull String chat, long seq, @NonNull String path) {
            this.account = account;
            this.chat = chat;
            this.seq = seq;
            this.path = path;
        }
    }

    @Dao
    public interface Messages {
        @Insert(onConflict = OnConflictStrategy.REPLACE) void put(Event event);
        @Query("SELECT * FROM Event WHERE account=:key AND chat=:chat AND seq<:before ORDER BY seq DESC LIMIT :count")
        List<Event> page(String key, String chat, long before, int count);
        @Query("SELECT * FROM Event WHERE account=:key AND eventId=:id ORDER BY seq DESC LIMIT 1")
        Event get(String key, String id);
        @Query("DELETE FROM Event WHERE account=:key AND chat=:chat") void clear(String key, String chat);
        @Query("DELETE FROM Event WHERE account=:key") void clearAll(String key);
        @Query("SELECT * FROM Event WHERE account=:key AND seq=:seq") Event at(String key, long seq);
        @Query("DELETE FROM Event WHERE account=:key AND seq=:seq") void forget(String key, long seq);
        @Query("DELETE FROM Media WHERE account=:key AND seq=:seq") void forgetMedia(String key, long seq);
        @Query("DELETE FROM Reaction WHERE account=:key AND target=:target") void forgetReaction(String key, String target);
        @Insert(onConflict = OnConflictStrategy.REPLACE) void keep(Media file);
        @Query("SELECT path FROM Media WHERE account=:key AND seq=:seq") String mediaPath(String key, long seq);
        @Query("DELETE FROM Media WHERE account=:key AND chat=:chat AND seq<=:through")
        void clearMedia(String key, String chat, long through);
        @Query("DELETE FROM Media WHERE account=:key") void clearAllMedia(String key);
        @Insert void enqueue(Pending item);
        @Update void update(Pending item);
        @Query("SELECT * FROM Pending WHERE account=:key ORDER BY position") List<Pending> pending(String key);
        @Query("SELECT * FROM Pending WHERE account=:key AND failure IS NULL ORDER BY position LIMIT 1")
        Pending first(String key);
        @Query("SELECT * FROM Pending WHERE account=:key AND client=:id") Pending find(String key, String id);
        @Query("DELETE FROM Pending WHERE account=:key AND client=:id") void remove(String key, String id);
        @Query("DELETE FROM Pending WHERE account=:key AND chat=:chat") void discardChat(String key, String chat);
        @Query("DELETE FROM Pending WHERE account=:key") void discardAll(String key);
        @Insert(onConflict = OnConflictStrategy.REPLACE) void react(Reaction reaction);
        @Query("SELECT * FROM Reaction WHERE account=:key") List<Reaction> reactions(String key);
        @Query("SELECT * FROM Reaction WHERE account=:key AND chat=:chat AND target=:target")
        Reaction reaction(String key, String chat, String target);
        @Query("DELETE FROM Reaction WHERE account=:key AND client=:client") void acknowledge(String key, String client);
        @Query("DELETE FROM Reaction WHERE account=:key AND chat=:chat") void discardReactions(String key, String chat);
        @Query("DELETE FROM Reaction WHERE account=:key") void discardAllReactions(String key);
    }

    public abstract Messages messages();
}
