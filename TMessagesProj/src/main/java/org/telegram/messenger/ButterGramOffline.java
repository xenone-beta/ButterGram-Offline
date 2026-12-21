package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_forum;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.tl.TL_wallet;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.Stars.StarsController;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Random;

/**
 * ButterGram offline mode: the client never talks to Telegram. Every request is answered here,
 * login accepts any phone number with the code 22222, and a local bot (@ButterBot) hands out
 * gifts, verification badges and so on. Set ENABLED to false for a normal online build.
 */
public class ButterGramOffline {

    public static final boolean ENABLED = true;
    public static final String CODE = "22222";

    private static final long BOT_ID = 7000000001L;
    private static final long SYS_ID = 777000L;
    private static final String PREFS = "buttergram_offline";

    private static final Random random = new Random();

    private static final class Rec {
        int id;
        int date;
        boolean out;
        String text;
        long peer = BOT_ID;
        String mkind = "";
        String mpath = "";
        String mname = "";
        String mmime = "";
        String mx = "";
        long paid;
        int mw;
        int mh;
        long mid;
        long from;
        String mkb = "";
        int topic, reply;
        boolean automatic;
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Rec> records = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static boolean loaded;

    // ---------------------------------------------------------------- persistence

    private static long activeId = -1;
    private static boolean worldLoaded;

    /** Data shared by every local account: gift catalog, badges, contacts, mini app token. */
    private static SharedPreferences world() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static long legacyId() {
        return world().getLong("self_id", 1000000001L);
    }

    private static SharedPreferences prefsOf(long id) {
        if (id == legacyId()) {
            return world();
        }
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS + "_p" + id, Context.MODE_PRIVATE);
    }

    private static long activeProfile() {
        return activeId < 0 ? legacyId() : activeId;
    }

    /** Data of the account that is active right now (profile, wallet, chats, own gifts). */
    private static SharedPreferences prefs() {
        return prefsOf(activeProfile());
    }

    private static JSONObject registry() {
        JSONObject o;
        try {
            o = new JSONObject(world().getString("profiles", "{}"));
        } catch (Exception e) {
            o = new JSONObject();
        }
        try {
            boolean has = false;
            final java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                if (o.getLong(it.next()) == legacyId()) has = true;
            }
            if (!has) {
                final String lp = world().getString("phone", "70000000000");
                o.put(lp.isEmpty() ? "legacy" : lp, legacyId());
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return o;
    }

    private static boolean isProfile(long id) {
        try {
            final JSONObject o = registry();
            final java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                if (o.getLong(it.next()) == id) return true;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    private static boolean isOtherProfile(long id) {
        return id != selfId() && isProfile(id);
    }

    private static ArrayList<Long> allProfiles() {
        final ArrayList<Long> out = new ArrayList<>();
        try {
            final JSONObject o = registry();
            final java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                out.add(o.getLong(it.next()));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static long profileFor(String digits) {
        try {
            final JSONObject o = registry();
            if (o.has(digits)) {
                return o.getLong(digits);
            }
            long max = legacyId();
            final java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                max = Math.max(max, o.getLong(it.next()));
            }
            final long id = max + 1;
            o.put(digits, id);
            world().edit().putString("profiles", o.toString()).apply();
            prefsOf(id).edit().putString("phone", digits).putString("name", "Аккаунт " + (o.length() - 1)).apply();
            log("new local account " + id + " for +" + digits);
            return id;
        } catch (Exception e) {
            FileLog.e(e);
            return legacyId();
        }
    }

    private static long slotId(int account) {
        final long v = world().getLong("slot_" + account, -1);
        if (v >= 0) return v;
        return account == 0 ? legacyId() : -1;
    }

    private static int slotOf(long profileId) {
        for (int a = 0; a < 10; a++) {
            if (slotId(a) == profileId && prefsOf(profileId).getBoolean("logged_in", false)) {
                return a;
            }
        }
        return -1;
    }

    private static void enterProfile(long id) {
        synchronized (ButterGramOffline.class) {
            if (activeId == id) {
                return;
            }
            activeId = id;
            records.clear();
            myGifts.clear();
            chats.clear();
            stories.clear();
            loaded = false;
            load();
        }
    }

    private static <T> T asProfile(long pid, java.util.function.Supplier<T> sup) {
        synchronized (ButterGramOffline.class) {
            final long back = activeId;
            try {
                enterProfile(pid);
                return sup.get();
            } finally {
                enterProfile(back);
            }
        }
    }

    private static void enter(int account) {
        synchronized (ButterGramOffline.class) {
            long id = slotId(account);
            if (id < 0) id = legacyId();
            enterProfile(id);
        }
    }

    private static void post(int account, Runnable r, long delay) {
        Utilities.stageQueue.postRunnable(() -> {
            synchronized (ButterGramOffline.class) {
                enter(account);
                r.run();
            }
        }, delay);
    }

    private static synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            final JSONArray arr = new JSONArray(prefs().getString("records", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.getJSONObject(i);
                final Rec r = new Rec();
                r.id = o.getInt("id");
                r.date = o.getInt("date");
                r.out = o.getBoolean("out");
                r.text = o.getString("text");
                r.peer = o.optLong("peer", BOT_ID);
                r.mkind = o.optString("mkind", "");
                r.mpath = o.optString("mpath", "");
                r.mname = o.optString("mname", "");
                r.mmime = o.optString("mmime", "");
                r.mx = o.optString("mx", "");
                r.topic = o.optInt("topic");
                r.reply = o.optInt("reply");
                r.paid = o.optLong("paid", 0);
                r.mw = o.optInt("mw", 0);
                r.mh = o.optInt("mh", 0);
                r.mid = o.optLong("mid", 0);
                r.from = o.optLong("from", 0);
                r.mkb = o.optString("mkb", "");
                records.add(r);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (!worldLoaded) {
            worldLoaded = true;
            loadCatalog();
            loadPersons();
        }
        loadMyGifts();
        loadChats();
        loadStories();
    }

    private static synchronized void save() {
        try {
            final JSONArray arr = new JSONArray();
            final int from = Math.max(0, records.size() - 400);
            for (int i = from; i < records.size(); i++) {
                final Rec r = records.get(i);
                final JSONObject o = new JSONObject();
                o.put("id", r.id);
                o.put("date", r.date);
                o.put("out", r.out);
                o.put("text", r.text);
                o.put("peer", r.peer);
                o.put("mkind", r.mkind);
                o.put("mpath", r.mpath);
                o.put("mname", r.mname);
                o.put("mmime", r.mmime);
                o.put("mx", r.mx);
                if (r.topic != 0) o.put("topic", r.topic);
                if (r.reply != 0) o.put("reply", r.reply);
                o.put("paid", r.paid);
                o.put("mw", r.mw);
                o.put("mh", r.mh);
                o.put("mid", r.mid);
                o.put("from", r.from);
                o.put("mkb", r.mkb);
                arr.put(o);
            }
            prefs().edit().putString("records", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static synchronized int nextId() {
        final int id = prefs().getInt("mid", 0) + 1;
        prefs().edit().putInt("mid", id).apply();
        return id;
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000L);
    }

    // ---------------------------------------------------------------- users

    private static long selfId() {
        return activeProfile();
    }

    private static TLRPC.TL_peerUser peer(long id) {
        final TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = id;
        return p;
    }

    private static final ArrayList<String> LOGS = new ArrayList<>();

    public static synchronized void log(String m) {
        LOGS.add(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " " + m);
        while (LOGS.size() > 120) {
            LOGS.remove(0);
        }
    }

    private static int acc() {
        return UserConfig.selectedAccount;
    }

    private static void fixFlags(TLRPC.TL_user u) {
        int f = 1 | 2; // access hash, first name
        if (u.last_name != null) f |= 4;
        if (u.username != null) f |= 8;
        if (u.phone != null) f |= 16;
        if (u.photo != null) f |= 32;
        if (u.status != null) f |= 64;
        if (u.emoji_status != null) f |= (1 << 30);
        u.flags = f;
        int f2 = 0;
        if (u.usernames != null && !u.usernames.isEmpty()) f2 |= 1;
        if (u.bot_verification_icon != 0) f2 |= (1 << 14);
        if (u.bot_can_edit) f2 |= 2;
        if (u.send_paid_messages_stars > 0) f2 |= (1 << 15);
        u.flags2 = f2;
    }

    private static TLRPC.TL_user bot() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = BOT_ID;
        u.access_hash = 1;
        u.first_name = "Gift Studio";
        u.username = "GiftStudioBot";
        u.bot = true;
        u.bot_nochats = true;
        u.bot_info_version = 2;
        u.bot_can_edit = true;
        u.verified = true;
        u.contact = true;
        final TLRPC.TL_userStatusOnline st = new TLRPC.TL_userStatusOnline();
        st.expires = now() + 3600;
        u.status = st;
        fixFlags(u);
        return u;
    }

    private static TLRPC.TL_user sysUser() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = SYS_ID;
        u.access_hash = 1;
        u.first_name = "Telegram";
        u.verified = true;
        final TLRPC.TL_userStatusRecently st = new TLRPC.TL_userStatusRecently();
        u.status = st;
        fixFlags(u);
        return u;
    }

    private static ArrayList<String> collUsernames() {
        final ArrayList<String> out = new ArrayList<>();
        try {
            final JSONArray a = new JSONArray(prefs().getString("coll_users", "[]"));
            for (int i = 0; i < a.length(); i++) {
                out.add(a.getString(i));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return out;
    }

    private static void applyPrefs(TLRPC.TL_user u) {
        u.first_name = prefs().getString("name", "ButterGram");
        final String ln = prefs().getString("lastname", "");
        u.last_name = ln.isEmpty() ? null : ln;
        final String collPhone = prefs().getString("coll_phone", "");
        u.phone = collPhone.isEmpty() ? prefs().getString("phone", "70000000000") : collPhone;
        final long badge = prefs().getLong("badge", 0);
        final boolean hasBadge = badgeById(badge) != null;
        // the blue tick would hide a custom verification icon in the profile header
        u.verified = prefs().getBoolean("verified", false) && !hasBadge;
        u.premium = prefs().getBoolean("premium", false);
        u.scam = prefs().getBoolean("scam", false);
        u.fake = prefs().getBoolean("fake", false);
        u.bot_verification_icon = hasBadge ? badge : verIconOf(selfId());
        u.photo = profilePhotoOf(selfId());
        u.send_paid_messages_stars = prefs().getLong("paid_price", 0);
        u.emoji_status = emojiStatusOf();
        final String un = prefs().getString("username", "");
        u.username = un.isEmpty() ? null : un;
        u.usernames = new ArrayList<>();
        final ArrayList<String> coll = collUsernames();
        boolean primarySeen = false;
        for (String c : coll) {
            final TLRPC.TL_username tu = new TLRPC.TL_username();
            tu.active = true;
            tu.editable = false;
            tu.username = c;
            u.usernames.add(tu);
            if (c.equalsIgnoreCase(un)) primarySeen = true;
        }
        if (!coll.isEmpty() && !un.isEmpty() && !primarySeen) {
            final TLRPC.TL_username tu = new TLRPC.TL_username();
            tu.active = true;
            tu.editable = true;
            tu.username = un;
            u.usernames.add(0, tu);
        }
        if (u.username == null && !coll.isEmpty()) {
            u.username = coll.get(0);
        }
    }

    private static TLRPC.TL_user self(int account) {
        final TLRPC.User cur = UserConfig.getInstance(account).getCurrentUser();
        final TLRPC.TL_user u;
        if (cur instanceof TLRPC.TL_user && cur.id == selfId()) {
            u = (TLRPC.TL_user) cur;
            if (!prefs().getBoolean("logged_in", false)) {
                prefs().edit().putBoolean("logged_in", true).apply();
            }
        } else {
            u = new TLRPC.TL_user();
            u.id = selfId();
            u.access_hash = 1;
            u.self = true;
        }
        applyPrefs(u);
        final TLRPC.TL_userStatusOnline st = new TLRPC.TL_userStatusOnline();
        st.expires = now() + 3600;
        u.status = st;
        fixFlags(u);
        return u;
    }

    private static void addUsers(ArrayList<TLRPC.User> to, int account) {
        to.add(bot());
        to.add(sysUser());
        to.add(fatherUser());
        to.add(fragmentUser());
        for (Person p : persons) {
            to.add(personUser(p));
        }
        to.add(self(account));
        for (long pid : allProfiles()) {
            if (pid != selfId()) to.add(localUser(pid));
        }
    }

    // ---------------------------------------------------------------- messages

    private static TLRPC.Message build(Rec r, boolean unread) {
        if (r.mkind.equals("tgift") || r.mkind.equals("offer")) {
            try {
                final TLRPC.Message tm = r.mkind.equals("offer") ? buildOffer(r, unread) : buildTgift(r, unread);
                if (tm != null) return tm;
            } catch (Throwable t) {
                log("tgift message failed: " + t);
                FileLog.e(t);
            }
        }
        if (r.mkind.equals("sgift") || r.mkind.equals("ugift")) {
            try {
                final TLRPC.Message gm = buildGift(r, unread);
                if (gm != null) {
                    return gm;
                }
            } catch (Throwable t) {
                log("gift message failed: " + t);
                FileLog.e(t);
            }
        }
        if (r.mkind.equals("tonx")) {
            long nano = 0;
            try {
                nano = Long.parseLong(r.mx);
            } catch (Exception ignore) {
            }
            final TLRPC.TL_messageService ms = new TLRPC.TL_messageService();
            ms.id = r.id;
            ms.date = r.date;
            ms.out = r.out;
            ms.unread = unread && !r.out;
            ms.peer_id = peerOf(r.peer);
            ms.dialog_id = r.peer;
            ms.from_id = peer(r.out ? selfId() : r.peer);
            ms.flags = 256 | (r.out ? 2 : 0);
            final TLRPC.TL_messageActionGramTransfer ac = new TLRPC.TL_messageActionGramTransfer();
            ac.amount = nano;
            ac.peer_address = r.mname;
            ac.transaction_id = "bg" + r.id + "_" + r.date;
            if (r.mmime != null && !r.mmime.isEmpty()) ac.comment = r.mmime;
            ms.action = ac;
            return ms;
        }
        if (r.mkind.equals("chcreate") || r.mkind.equals("topic")) {
            final Chat cc = chatById(-r.peer);
            final TLRPC.TL_messageService ms = new TLRPC.TL_messageService();
            ms.id = r.id;
            ms.date = r.date;
            ms.out = true;
            ms.peer_id = peerOf(r.peer);
            ms.dialog_id = r.peer;
            ms.flags = 2;
            if (cc != null && cc.broadcast) {
                ms.post = true;
                ms.flags |= 16384;
            } else {
                ms.from_id = peer(selfId());
                ms.flags |= 256;
            }
            final TLRPC.TL_messageActionChannelCreate ac = new TLRPC.TL_messageActionChannelCreate();
            ac.title = r.text;
            ms.action = ac;
            if ("topic".equals(r.mkind)) {
                TLRPC.TL_messageActionTopicCreate action = new TLRPC.TL_messageActionTopicCreate();
                action.title = r.text;
                action.icon_color = r.mw;
                action.icon_emoji_id = r.mid;
                if (r.mid != 0) action.flags |= 1;
                ms.action = action;
                ms.out = r.out;
                ms.from_id = peer(r.out ? selfId() : r.from);
                if (!r.out) ms.flags &= ~2;
            }
            return ms;
        }
        final TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = r.id;
        m.date = r.date;
        m.message = r.text;
        m.out = r.out;
        m.unread = unread;
        m.flags = (r.out ? 2 : 0);
        if (r.paid > 0) {
            m.paid_message_stars = r.paid;
            m.flags2 |= 64;
        }
        if (r.peer < 0) {
            m.pinned = pins(-r.peer).contains(""+r.id);
            m.noforwards = world().getBoolean("protected:"+(-r.peer),false);
            final Chat cc = chatById(-r.peer);
            final boolean bc = cc != null && cc.broadcast;
            m.peer_id = peerOf(r.peer);
            if (bc) {
                m.post = true;
                m.flags |= 16384;
            } else if (r.out) {
                m.from_id = peer(selfId());
                m.flags |= 256;
            } else if (r.from != 0) {
                m.from_id = peer(r.from);
                m.flags |= 256;
            }
        } else {
            m.flags |= 256;
            m.from_id = peer(r.out ? selfId() : r.peer);
            m.peer_id = peer(r.out ? r.peer : selfId());
        }
        m.dialog_id = r.peer;
        try {
            decorateThread(m, r);
            if ("poll".equals(r.mkind)) {
                m.media = pollMedia(r.mid);
                m.flags |= 512;
            } else if (r.mkind.equals("doc")) {
                final TLRPC.TL_messageMediaDocument mm = new TLRPC.TL_messageMediaDocument();
                mm.flags = 1;
                mm.document = uploadedDoc(r);
                m.media = mm;
                m.flags |= 512;
            } else if (r.mkind.equals("sticker")) {
                final Pack bpk = packOfItem(r.mid);
                if (bpk != null) {
                    final TLRPC.TL_messageMediaDocument sm = new TLRPC.TL_messageMediaDocument();
                    sm.flags = 1;
                    sm.document = packDoc(acc(), bpk, itemOf(bpk, r.mid));
                    m.media = sm;
                    m.flags |= 512;
                }
            } else if (r.mkind.equals("photo")) {
                final TLRPC.TL_messageMediaPhoto mm = new TLRPC.TL_messageMediaPhoto();
                mm.flags = 1;
                mm.photo = uploadedPhoto(r);
                m.media = mm;
                m.flags |= 512;
            }
        } catch (Throwable t) {
            log("media build failed: " + t);
            FileLog.e(t);
        }
        addLinkEntities(m);
        if (m.media == null && m.message != null) {
            final TLRPC.MessageMedia wm = webPageMedia(acc(), m.message);
            if (wm != null) {
                m.media = wm;
                m.flags |= 512;
            }
        }
        if (r.mkb != null && !r.mkb.isEmpty()) {
            final TLRPC.TL_replyInlineMarkup mk = new TLRPC.TL_replyInlineMarkup();
            for (String row : r.mkb.split(";")) {
                final org.telegram.tgnet.tl.TL_keyboard.TL_keyboardInlineButtonRow br = new org.telegram.tgnet.tl.TL_keyboard.TL_keyboardInlineButtonRow();
                for (String b : row.split("\\|")) {
                    final int k = b.indexOf(',');
                    if (k <= 0) continue;
                    final org.telegram.tgnet.tl.TL_keyboard.TL_keyboardInlineButton kb = new org.telegram.tgnet.tl.TL_keyboard.TL_keyboardInlineButton();
                    kb.text = b.substring(0, k);
                    final org.telegram.tgnet.tl.TL_keyboard.TL_inlineButtonTypeCallback ty = new org.telegram.tgnet.tl.TL_keyboard.TL_inlineButtonTypeCallback();
                    try {
                        ty.data = b.substring(k + 1).getBytes("UTF-8");
                    } catch (Exception e) {
                        ty.data = new byte[0];
                    }
                    kb.type = ty;
                    br.buttons.add(kb);
                }
                if (!br.buttons.isEmpty()) mk.rows.add(br);
            }
            m.reply_markup = mk;
            m.flags |= 64;
        }
        return m;
    }

    // ---------------------------------------------------------------- link previews for t.me links

    private static final java.util.regex.Pattern TME_RE = java.util.regex.Pattern.compile(
            "(?i)(?:https?://)?(?:www\\.)?(?:t|telegram)\\.(?:me|dog)/(@?[A-Za-z0-9_]+)(?:/([A-Za-z0-9_\\-]+))?");
    private static final java.util.Set<String> TME_RESERVED = new java.util.HashSet<>(java.util.Arrays.asList(
            "joinchat", "c", "s", "share", "proxy", "socks", "setlanguage", "addtheme", "boost", "giftcode", "invoice", "m", "contact", "login", "addlist", "bg", "confirmphone", "iv", "addstickers", "addemoji", "nft", "addtheme", "login", "web", "k", "a"));

    private static TLRPC.TL_webPage mkPage(String url, String type, String title, String desc) {
        final TLRPC.TL_webPage w = new TLRPC.TL_webPage();
        w.id = (url.hashCode() & 0x7fffffffL) + 6000000000000L;
        w.url = url;
        w.display_url = url.replace("https://", "");
        w.hash = 0;
        w.type = type;
        w.site_name = "Telegram";
        w.flags |= 1 | 2;
        if (title != null && !title.isEmpty()) {
            w.title = title;
            w.flags |= 4;
        }
        if (desc != null && !desc.isEmpty()) {
            w.description = desc;
            w.flags |= 8;
        }
        return w;
    }

    private static TLRPC.MessageMedia webPageMedia(int account, String text) {
        if (text == null || text.isEmpty() || !text.toLowerCase().contains("me/")) return null;
        try {
            final java.util.regex.Matcher mt = TME_RE.matcher(text);
            if (!mt.find()) return null;
            final String a = mt.group(1).replace("@", "");
            final String b = mt.group(2);
            final String url = "https://t.me/" + a + (b == null ? "" : "/" + b);
            TLRPC.TL_webPage w = null;
            if (a.equalsIgnoreCase("nft") && b != null) {
                final ArrayList<Found> fl = findAll(b, 0, false);
                if (fl.isEmpty()) return null;
                final TL_stars.TL_starGiftUnique ug = uniqueFor(account, fl.get(0));
                w = mkPage(url, "telegram_nft", ug.title + " #" + ug.num, null);
                final TLRPC.TL_webPageAttributeUniqueStarGift at = new TLRPC.TL_webPageAttributeUniqueStarGift();
                at.gift = ug;
                w.attributes.add(at);
                w.flags |= 1 << 12;
            } else if ((a.equalsIgnoreCase("addstickers") || a.equalsIgnoreCase("addemoji")) && b != null) {
                final Pack p = packByShort(b);
                if (p == null) return null;
                w = mkPage(url, "telegram_stickerset", p.title, p.emoji ? "Emojipack with " + p.items.size() + " emoji." : "Sticker pack with " + p.items.size() + " stickers.");
                final TLRPC.TL_webPageAttributeStickerSet at = new TLRPC.TL_webPageAttributeStickerSet();
                at.emojis = p.emoji;
                for (int i = 0; i < p.items.size() && i < 4; i++) at.stickers.add(packDoc(account, p, p.items.get(i)));
                w.attributes.add(at);
                w.flags |= 1 << 12;
            } else if (!TME_RESERVED.contains(a.toLowerCase())) {
                Chat found = null;
                for (Chat c : chats) {
                    if (!c.username.isEmpty() && c.username.equalsIgnoreCase(a)) found = c;
                }
                if (found != null) {
                    w = mkPage(url, found.broadcast ? "telegram_channel" : "telegram_megagroup", found.title, found.about == null || found.about.isEmpty() ? null : found.about);
                } else {
                    final TLRPC.User u = findByUsername(a);
                    if (u != null) {
                        w = mkPage(url, "telegram_user", null, "You can contact @" + a + " right away.");
                    }
                }
            }
            if (w == null) return null;
            final TLRPC.TL_messageMediaWebPage mm = new TLRPC.TL_messageMediaWebPage();
            mm.webpage = w;
            return mm;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    private static final java.util.regex.Pattern LINK_RE = java.util.regex.Pattern.compile(
            "(?i)(?:(?:https?://)?(?:www\\.)?(?:t|telegram)\\.(?:me|dog)/[A-Za-z0-9_@./?=&%+#~:\\-]+)|(?:https?://[^\\s<>\"]+)|(?<![A-Za-z0-9_@])@[A-Za-z][A-Za-z0-9_]{2,31}");

    private static void addLinkEntities(TLRPC.TL_message m) {
        if (m.message == null || m.message.isEmpty() || !m.entities.isEmpty()) return;
        m.entities.addAll(linkEntities(m.message));
        if (!m.entities.isEmpty()) m.flags |= 128;
    }

    private static java.util.ArrayList<TLRPC.MessageEntity> linkEntities(String t) {
        final java.util.ArrayList<TLRPC.MessageEntity> out = new java.util.ArrayList<>();
        if (t == null || t.isEmpty()) return out;
        final java.util.regex.Matcher x = LINK_RE.matcher(t);
        while (x.find()) {
            final int st = x.start();
            int en = x.end();
            while (en > st + 1 && ".,;:!?)]}\"'".indexOf(t.charAt(en - 1)) >= 0) en--;
            if (en - st < 3) continue;
            if (t.charAt(st) == '@') {
                final TLRPC.TL_messageEntityMention me = new TLRPC.TL_messageEntityMention();
                me.offset = st;
                me.length = en - st;
                out.add(me);
            } else {
                final TLRPC.TL_messageEntityUrl ue = new TLRPC.TL_messageEntityUrl();
                ue.offset = st;
                ue.length = en - st;
                out.add(ue);
            }
        }
        return out;
    }

    private static void copyFile(File src, File dst) throws java.io.IOException {
        if (dst.exists() && dst.length() == src.length()) {
            return;
        }
        dst.getParentFile().mkdirs();
        try (FileInputStream in = new FileInputStream(src); FileOutputStream os = new FileOutputStream(dst)) {
            final byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        }
    }

    private static TLRPC.TL_document uploadedDoc(Rec r) throws java.io.IOException {
        final TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = r.mid;
        d.access_hash = 1;
        d.file_reference = new byte[0];
        d.date = r.date;
        d.dc_id = 2;
        d.mime_type = r.mmime == null || r.mmime.isEmpty() ? "application/octet-stream" : r.mmime;
        final TLRPC.TL_documentAttributeFilename fn = new TLRPC.TL_documentAttributeFilename();
        fn.file_name = r.mname;
        d.attributes.add(fn);
        if (r.mx != null && r.mx.startsWith("video:")) {
            SerializedData in = unpack(r.mx.substring(6));
            d.attributes.add(0, TLRPC.DocumentAttribute.TLdeserialize(in, in.readInt32(true), true));
        } else if (r.mx != null && !r.mx.isEmpty()) {
            final String[] px = r.mx.split("\t", -1);
            final TLRPC.TL_documentAttributeAudio au = new TLRPC.TL_documentAttributeAudio();
            au.voice = px[0].equals("V");
            au.duration = r.mw;
            if (px.length > 1 && !px[1].isEmpty()) {
                au.title = px[1];
                au.flags |= 1;
            }
            if (px.length > 2 && !px[2].isEmpty()) {
                au.performer = px[2];
                au.flags |= 2;
            }
            d.attributes.add(0, au);
        }
        final File src = new File(r.mpath);
        d.size = src.length();
        if (src.exists()) {
            copyFile(src, FileLoader.getInstance(acc()).getPathToAttach(d, false));
            copyFile(src, FileLoader.getInstance(acc()).getPathToAttach(d, true));
        }
        return d;
    }

    private static TLRPC.TL_photo uploadedPhoto(Rec r) throws java.io.IOException {
        final TLRPC.TL_photo p = new TLRPC.TL_photo();
        p.id = r.mid;
        p.access_hash = 1;
        p.file_reference = new byte[0];
        p.date = r.date;
        p.dc_id = 2;
        final TLRPC.TL_photoSize ps = new TLRPC.TL_photoSize();
        ps.type = "x";
        ps.w = r.mw;
        ps.h = r.mh;
        final File src = new File(r.mpath);
        ps.size = (int) src.length();
        ps.location = new TLRPC.TL_fileLocationToBeDeprecated();
        ps.location.volume_id = -p.id;
        ps.location.local_id = 'x';
        p.sizes.add(ps);
        if (src.exists()) {
            copyFile(src, FileLoader.getInstance(acc()).getPathToAttach(ps, true));
            copyFile(src, FileLoader.getInstance(acc()).getPathToAttach(ps, false));
        }
        return p;
    }

    private static synchronized Rec add(long peerId, boolean out, String text) {
        load();
        final Rec r = new Rec();
        r.id = peerId < 0 && out ? nextSharedId() : nextId();
        r.date = now();
        r.out = out;
        r.text = text;
        r.peer = peerId;
        records.add(r);
        save();
        return r;
    }

    private static Rec add(boolean out, String text) {
        return add(BOT_ID, out, text);
    }

    private static Rec lastOf(long peerId) {
        for (int i = records.size() - 1; i >= 0; i--) {
            if (records.get(i).peer == peerId) {
                return records.get(i);
            }
        }
        return null;
    }

    private static TLRPC.TL_updates_state state() {
        final TLRPC.TL_updates_state s = new TLRPC.TL_updates_state();
        s.pts = Math.max(1, MessagesStorage.getInstance(UserConfig.selectedAccount).getLastPtsValue());
        s.qts = 0;
        s.date = now();
        s.seq = 0;
        s.unread_count = 0;
        return s;
    }

    private static TLRPC.TL_dialog dialog(long peerId) {
        load();
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.peer = peerOf(peerId);
        final Rec last = lastOf(peerId);
        d.top_message = last == null ? 0 : last.id;
        d.unread_count = 0;
        d.read_inbox_max_id = d.top_message;
        d.read_outbox_max_id = d.top_message;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        final Chat dc = peerId < 0 ? chatById(-peerId) : null;
        d.pts = dc == null ? 1 : dc.pts;
        return d;
    }

    private static void deliver(int account, Rec r, boolean unread) {
        enter(account);
        if (r.peer < 0) {
            final Chat c = chatById(-r.peer);
            if (c == null) return;
            final TLRPC.TL_updates cu = chatUpdates(c, null, account);
            cu.updates.clear();
            TL_update.TL_updateNewChannelMessage event = new TL_update.TL_updateNewChannelMessage();
            event.message = build(r, unread);
            event.pts = c.pts;
            event.pts_count = 1;
            cu.updates.add(event);
            MessagesController.getInstance(account).processUpdates(cu, false);
            return;
        }
        final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
        un.message = build(r, unread);
        un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
        un.pts_count = 1;
        final TLRPC.TL_updates upd = new TLRPC.TL_updates();
        upd.updates.add(un);
        addUsers(upd.users, account);
        upd.date = now();
        upd.seq = 0;
        MessagesController.getInstance(account).processUpdates(upd, false);
    }

    private static void botSay(int account, String text) {
        post(account, () -> {
            final Rec r = add(BOT_ID, false, text);
            deliver(account, r, true);
        }, 600);
    }

    /** A message from the "Telegram" service account (777000). */
    private static void sysSay(int account, String text) {
        post(account, () -> {
            final Rec r = add(SYS_ID, false, text);
            deliver(account, r, true);
        }, 300);
    }

    // ---------------------------------------------------------------- request handling

    private static TLRPC.TL_error error(String text) {
        final TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = 400;
        e.text = text;
        return e;
    }

    /** Neutral reply for requests nobody handles: tries the usual empty answers (true / empty list / no changes). */
    private static String peerInfo(TLObject req) {
        final StringBuilder sb = new StringBuilder();
        try {
            for (String fn : new String[]{"peer", "channel", "chat_id", "from_peer", "to_peer"}) {
                try {
                    final java.lang.reflect.Field f = req.getClass().getField(fn);
                    final Object v = f.get(req);
                    if (v != null) sb.append(" ").append(fn).append("=").append(v.getClass().getSimpleName()).append(v instanceof TLObject ? "" : ":" + v);
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /** Harmless empty results for read requests the offline world has nothing for. */
    private static TLObject emptyAnswer(TLObject req) {
        if (req instanceof TLRPC.TL_messages_search || req instanceof TLRPC.TL_messages_getSavedHistory || req instanceof TLRPC.TL_messages_getScheduledHistory) {
            final TLRPC.TL_messages_messages r = new TLRPC.TL_messages_messages();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getSavedDialogs) {
            return new TLRPC.TL_messages_savedDialogs();
        }
        return null;
    }

    private static TLObject defaultAnswer(TLObject req) {
        final int[] ctors = {0x997275b5, 0x1cb5c415, 0xe317af7e};
        for (int c : ctors) {
            try {
                final org.telegram.tgnet.SerializedData sd = new org.telegram.tgnet.SerializedData(new byte[8]);
                final TLObject o = req.deserializeResponse(sd, c, false);
                if (o != null) return o;
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    /** @return true when the request was answered here (always, in offline mode). */
    public static boolean intercept(int account, TLObject req, RequestDelegate cb, RequestDelegateTimestamp cbt) {
        TLObject res = null;
        TLRPC.TL_error err = null;
        try {
            synchronized (ButterGramOffline.class) {
                enter(account);
                res = answer(account, req);
            }
        } catch (IllegalStateException t) {
            final String m = t.getMessage();
            err = error(m != null && m.startsWith("ERR:") ? m.substring(4) : "OFFLINE_MODE");
            if (m == null || !m.startsWith("ERR:")) {
                log("ISE in " + req.getClass().getSimpleName() + ": " + m + (t.getStackTrace().length > 0 ? " at " + t.getStackTrace()[0] : ""));
            }
        } catch (Throwable t) {
            FileLog.e(t);
            log("EXC in " + req.getClass().getSimpleName() + ": " + t + (t.getStackTrace().length > 0 ? " at " + t.getStackTrace()[0] : ""));
        }
        if (res == null && err == null) {
            res = emptyAnswer(req);
            if (res == null) res = defaultAnswer(req);
            if (res != null) {
                log("default answer for " + req.getClass().getSimpleName() + " -> " + res.getClass().getSimpleName());
            } else {
                log("unhandled " + req.getClass().getSimpleName() + peerInfo(req));
                err = error("OFFLINE_MODE");
            }
        } else if (err != null) {
            if (!"STICKERSET_INVALID".equals(err.text)) log(req.getClass().getSimpleName() + " -> " + err.text);
        }
        final TLObject fres = res;
        final TLRPC.TL_error ferr = err;
        Utilities.stageQueue.postRunnable(() -> {
            try {
                if (cb != null) {
                    cb.run(fres, ferr);
                } else if (cbt != null) {
                    cbt.run(fres, ferr, System.currentTimeMillis());
                } else if (fres instanceof TLRPC.Updates) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) fres, false);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
        return true;
    }

    private static boolean isSelfPeer(TLRPC.InputPeer p) {
        return p instanceof TLRPC.TL_inputPeerSelf || (p instanceof TLRPC.TL_inputPeerUser && (p.user_id == selfId() || p.user_id == UserConfig.getInstance(acc()).getClientUserId()));
    }

    // ---------------------------------------------------------------- profile music, chat themes, wallpapers

    private static final java.util.concurrent.ConcurrentHashMap<Long, JSONObject> uploadedMusic = new java.util.concurrent.ConcurrentHashMap<>();

    private static JSONObject musicEntry(Rec r) throws Exception {
        final JSONObject o = new JSONObject();
        o.put("id", r.mid);
        o.put("path", r.mpath);
        o.put("name", r.mname);
        o.put("mime", r.mmime);
        o.put("dur", r.mw);
        final String[] px = r.mx.split("\t", -1);
        o.put("title", px.length > 1 ? px[1] : "");
        o.put("perf", px.length > 2 ? px[2] : "");
        return o;
    }

    private static JSONArray musicOf(long uid) {
        try {
            if (uid != selfId() && !isProfile(uid)) return new JSONArray();
            return new JSONArray(prefsOf(uid).getString("music", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static TLRPC.Document musicDoc(JSONObject o) throws Exception {
        final Rec r = new Rec();
        r.mid = o.getLong("id");
        r.mpath = o.getString("path");
        r.mname = o.optString("name", "music.mp3");
        r.mmime = o.optString("mime", "audio/mpeg");
        r.mw = o.optInt("dur", 0);
        r.mx = "A\t" + o.optString("title", "") + "\t" + o.optString("perf", "");
        r.date = now();
        return uploadedDoc(r);
    }

    private static TLRPC.Document firstMusic(long uid) {
        try {
            final JSONArray a = musicOf(uid);
            if (a.length() > 0) return musicDoc(a.getJSONObject(0));
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return null;
    }

    private static final String[][] CT = {
            // emoji, title, light accent, dark accent, light bg x4, dark bg x4
            {"🌈", "Rainbow", "3E88F7", "5AA9FF", "DBDDBB", "6BA587", "D5D88D", "88B884", "1E2A3A", "122033", "2B3A55", "0E1726"},
            {"🐳", "Ocean", "2C8CC9", "4FB4F0", "C5E3F2", "7FBBD9", "A9D8E8", "5FA8C6", "0B2233", "103046", "0A1C2B", "164057"},
            {"🌸", "Sakura", "D5588C", "F27AAE", "F7D6E3", "E9A9C4", "FBE3EC", "EFB9CF", "35182A", "4A2238", "2A1222", "5A2B45"},
            {"🍀", "Clover", "3E9B4F", "5CC46F", "D4E8C2", "9BCB8C", "C5E0B1", "86C27A", "142A1A", "1C3A24", "0F2015", "24482E"},
            {"🔥", "Flame", "E0602B", "FF8450", "FBD9BE", "F0A46F", "FCE0C6", "F4B889", "3A1A10", "52240F", "2B120A", "66300F"},
            {"🌙", "Midnight", "6A5ACD", "8B7BFF", "D8D4F2", "B3A9E6", "E3DFF7", "C4BBEC", "15122E", "1E1A44", "0E0C22", "2A2460"},
            {"🍑", "Peach", "E5805B", "FF9F7A", "FBE1D2", "F3B79C", "FDEBDF", "F6C7AE", "3A2218", "502F22", "2B1A12", "633B2B"},
            {"👨‍🏫", "Teacher", "3F8F6B", "5CCB9A", "D3E8DA", "8CC4A6", "C2E0CF", "A5D3B8", "11261E", "183428", "0B1A14", "21463A"},
            {"🌷", "Tulip", "E0558A", "FF7DAE", "FAD4E2", "F2A0BE", "FBE0EA", "F5B5CB", "34131F", "4B1B2D", "260D17", "5D2438"},
            {"💜", "Violet", "8E5BD8", "B084FF", "E4D6F7", "C2A5EC", "EBDFFA", "CDB5F0", "1F1233", "2D1A4A", "170D27", "3A2262"},
            {"🎄", "Holiday", "C23B3B", "4FB06A", "F3D2D2", "9FD0AB", "E8C0C0", "B3DABD", "1F3324", "3A1A1A", "152318", "4A2222"},
            {"🎮", "Arcade", "7A4DF0", "FF5CC8", "D9CEF8", "F3B5E2", "C9BBF3", "9ED4F5", "140F2E", "2A1050", "0B1F3A", "4A1448"},
            {"⭐", "Gold", "C9A227", "F0C94A", "F5EBC2", "E3CF86", "FAF2D2", "ECDC9E", "2E2810", "443A14", "221E0B", "574A18"},
    };

    private static int hx(String s) {
        return Integer.parseInt(s, 16);
    }

    private static TLRPC.TL_wallPaperNoFile gradWall(long id, int c1, int c2, int c3, int c4, int rot, boolean dark) {
        final TLRPC.TL_wallPaperNoFile w = new TLRPC.TL_wallPaperNoFile();
        w.id = id;
        w.dark = dark;
        w.flags = 4;
        final TLRPC.TL_wallPaperSettings s = new TLRPC.TL_wallPaperSettings();
        s.flags = 1 | 16 | 32 | 64;
        s.background_color = c1;
        s.second_background_color = c2;
        s.third_background_color = c3;
        s.fourth_background_color = c4;
        s.rotation = rot;
        w.settings = s;
        return w;
    }

    private static TLRPC.TL_themeSettings ctSettings(String[] t, boolean dark, int i) {
        final TLRPC.TL_themeSettings s = new TLRPC.TL_themeSettings();
        s.flags = 1 | 2;
        if (dark) {
            s.base_theme = new TLRPC.TL_baseThemeNight();
        } else {
            s.base_theme = new TLRPC.TL_baseThemeClassic();
        }
        final int acc = hx(t[dark ? 3 : 2]);
        s.accent_color = acc;
        s.message_colors.add(acc);
        s.message_colors.add(dark ? (acc & 0xFEFEFE) >> 1 | 0x101010 : Math.max(0, acc - 0x202020));
        final int o = dark ? 8 : 4;
        s.wallpaper = gradWall(9200000000L + i * 2 + (dark ? 1 : 0), hx(t[o]), hx(t[o + 1]), hx(t[o + 2]), hx(t[o + 3]), 45, dark);
        return s;
    }

    private static TL_account.TL_themes chatThemes() {
        final TL_account.TL_themes r = new TL_account.TL_themes();
        r.hash = 7;
        for (int i = 0; i < CT.length; i++) {
            final TLRPC.TL_theme th = new TLRPC.TL_theme();
            th.id = 9100000000L + i;
            th.access_hash = 1;
            th.slug = "bgtheme" + i;
            th.title = CT[i][1];
            th.for_chat = true;
            th.emoticon = CT[i][0];
            th.flags = 8 | 64;
            th.settings.add(ctSettings(CT[i], false, i));
            th.settings.add(ctSettings(CT[i], true, i));
            r.themes.add(th);
        }
        return r;
    }

    private static TL_account.TL_wallPapers wallPapers() {
        final TL_account.TL_wallPapers r = new TL_account.TL_wallPapers();
        r.hash = 7;
        for (int i = 0; i < CT.length; i++) {
            r.wallpapers.add(gradWall(9300000000L + i, hx(CT[i][4]), hx(CT[i][5]), hx(CT[i][6]), hx(CT[i][7]), 45, false));
            r.wallpapers.add(gradWall(9400000000L + i, hx(CT[i][8]), hx(CT[i][9]), hx(CT[i][10]), hx(CT[i][11]), 45, true));
        }
        return r;
    }

    private static TLRPC.TL_updates emptyUpd() {
        final TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        u.seq = 0;
        return u;
    }

    private static JSONObject wpFiles() {
        try {
            return new JSONObject(world().getString("wpfiles", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static TLRPC.WallPaper wallOf(long peer) {
        try {
            final String s = prefs().getString("cw_" + peer, null);
            if (s == null) return null;
            return wallOfJson(new JSONObject(s));
        } catch (Throwable t) {
            return null;
        }
    }

    private static TLRPC.WallPaper wallOfJson(JSONObject o) {
        try {
            final String fp = o.optString("f", "");
            if (!fp.isEmpty() && new File(fp).exists()) {
                final Rec r = new Rec();
                r.mid = o.getLong("id");
                r.mpath = fp;
                r.mname = "wallpaper.jpg";
                r.mmime = o.optString("mime", "image/jpeg");
                r.date = now();
                final TLRPC.TL_document doc = uploadedDoc(r);
                final android.graphics.BitmapFactory.Options bo = new android.graphics.BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(fp, bo);
                final TLRPC.TL_documentAttributeImageSize is = new TLRPC.TL_documentAttributeImageSize();
                is.w = bo.outWidth;
                is.h = bo.outHeight;
                doc.attributes.add(is);
                final TLRPC.TL_wallPaper wf = new TLRPC.TL_wallPaper();
                wf.id = o.getLong("id");
                wf.access_hash = 1;
                wf.slug = "wp" + wf.id;
                wf.document = doc;
                wf.flags = 4;
                final TLRPC.TL_wallPaperSettings ws = new TLRPC.TL_wallPaperSettings();
                ws.flags = 8;
                ws.intensity = 0;
                ws.blur = o.optBoolean("blur");
                ws.motion = o.optBoolean("motion");
                wf.settings = ws;
                return wf;
            }
            final TLRPC.TL_wallPaperNoFile w = gradWall(o.getLong("id"), o.optInt("c1"), o.optInt("c2"), o.optInt("c3"), o.optInt("c4"), o.optInt("rot"), o.optBoolean("dark"));
            return w;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Paid messages: returns the price charged for this send (0 = free), debits the sender and credits the recipient. */
    private static long paidCheck(int account, long to, long allow) {
        if (to <= 0 || !isOtherProfile(to)) return 0;
        final long price = prefsOf(to).getLong("paid_price", 0);
        if (price <= 0) return 0;
        for (Rec r : records) {
            // the recipient has already written to me: no charge
            if (r.peer == to && !r.out) return 0;
        }
        if (allow < price) {
            throw new IllegalStateException("ERR:ALLOW_PAYMENT_REQUIRED_" + price);
        }
        final long bal = prefs().getLong("stars", 100000L);
        if (bal < price) {
            throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
        }
        setStars(account, bal - price);
        tx(account, -price, false, "Paid message", "", to);
        aucCredit(to, price * 85 / 100, "Paid message");
        log("paid message " + selfId() + " -> " + to + " price=" + price);
        return price;
    }

    /** upload.getFile: the client asks for a file that is missing from its cache (after "clear cache" etc.); rebuild it from our own sources. */
    private static File fileForLocation(int account, TLRPC.InputFileLocation loc) {
        try {
            if (loc instanceof TLRPC.TL_inputPeerPhotoFileLocation) {
                final TLRPC.TL_inputPeerPhotoFileLocation pl = (TLRPC.TL_inputPeerPhotoFileLocation) loc;
                long uid = toId(pl.peer);
                if (pl.peer instanceof TLRPC.TL_inputPeerSelf) uid = selfId();
                final File f = avaFile(uid);
                if (f.exists()) return f;
            }
            if (loc instanceof TLRPC.TL_inputPhotoFileLocation) {
                final long pid = ((TLRPC.TL_inputPhotoFileLocation) loc).id;
                for (long uid : allProfiles()) {
                    if (avaId(uid) == pid && avaFile(uid).exists()) return avaFile(uid);
                }
            }
            if (loc instanceof TLRPC.TL_inputDocumentFileLocation) {
                final TLRPC.TL_inputDocumentFileLocation dl = (TLRPC.TL_inputDocumentFileLocation) loc;
                TLRPC.Document d = null;
                for (Rec r : records) {
                    if (r.mid == dl.id && r.mpath != null && !r.mpath.isEmpty() && new File(r.mpath).exists()) {
                        d = uploadedDoc(r);
                        break;
                    }
                }
                if (d == null) d = emojiDoc(account, dl.id);
                if (d == null) return null;
                if (dl.thumb_size != null && !dl.thumb_size.isEmpty()) {
                    for (TLRPC.PhotoSize ps : d.thumbs) {
                        if (dl.thumb_size.equals(ps.type)) {
                            final File tf = FileLoader.getInstance(account).getPathToAttach(ps, false);
                            if (tf.exists()) return tf;
                        }
                    }
                    return null;
                }
                final File f = FileLoader.getInstance(account).getPathToAttach(d, false);
                if (f.exists() && f.length() > 0) return f;
                final File f2 = FileLoader.getInstance(account).getPathToAttach(d, true);
                if (f2.exists() && f2.length() > 0) return f2;
            }
        } catch (Throwable t) {
            log("fileForLocation failed: " + t);
        }
        return null;
    }

    // ---------------------------------------------------------------- v54: Money wallet (local simulation)

    private static String walletB64(String seed, int len) {
        try {
            final java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            final byte[] a = md.digest((seed + "a").getBytes("UTF-8"));
            final byte[] b = md.digest((seed + "b").getBytes("UTF-8"));
            final byte[] all = new byte[64];
            System.arraycopy(a, 0, all, 0, 32);
            System.arraycopy(b, 0, all, 32, 32);
            final String s = android.util.Base64.encodeToString(all, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            return s.substring(0, len);
        } catch (Exception e) {
            return "0000000000000000000000000000000000000000000000";
        }
    }

    private static String walletAddrOf(long pid) {
        try {
            final byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(("bg-wallet-" + pid).getBytes("UTF-8"));
            final byte[] raw = new byte[36];
            raw[0] = 0x51;
            raw[1] = 0;
            System.arraycopy(h, 0, raw, 2, 32);
            int crc = 0;
            for (int i = 0; i < 34; i++) {
                crc ^= (raw[i] & 0xff) << 8;
                for (int k = 0; k < 8; k++) {
                    crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1);
                    crc &= 0xffff;
                }
            }
            raw[34] = (byte) (crc >> 8);
            raw[35] = (byte) crc;
            return android.util.Base64.encodeToString(raw, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "UQ" + walletB64("bg-wallet-" + pid, 46);
        }
    }

    private static String walletAddr() {
        return walletAddrOf(selfId());
    }

    public static boolean isWalletAddress(String addr) {
        return profileByWalletAddr(addr) != 0;
    }

    private static long profileByWalletAddr(String addr) {
        if (addr == null) return 0;
        for (long pid : allProfiles()) {
            if (addr.trim().equalsIgnoreCase(walletAddrOf(pid))) return pid;
        }
        return 0;
    }

    private static String nftAddr(long uid) {
        return "EQ" + walletB64("bg-nft-" + uid, 46);
    }

    private static TL_wallet.nftItem nftOf(int account, MyGift m) {
        final Def d = defById(m.def);
        if (d == null) return null;
        final TL_wallet.nftItem n = new TL_wallet.nftItem();
        n.address = nftAddr(m.uid);
        n.owner_address = walletAddr();
        n.index = String.valueOf(m.uid);
        n.name = d.title + " #" + m.num;
        n.collection_address = "EQ" + walletB64("bg-coll-" + d.id, 46);
        final String slug = d.title.replace(" ", "") + "-" + m.num;
        final TLRPC.TL_webDocument wd = new TLRPC.TL_webDocument();
        wd.url = "https://nft.fragment.com/gift/" + slug + ".webp";
        wd.mime_type = "image/webp";
        n.image = wd;
        n.content_url = wd;
        n.gift = uniqueOf(account, d, m);
        return n;
    }

    private static MyGift giftByNft(String address) {
        if (address == null) return null;
        for (MyGift m : myGifts) {
            if (m.wallet && address.equals(nftAddr(m.uid))) return m;
        }
        return null;
    }

    private static void wtxAdd(boolean incoming, long amount, long uid) {
        wtxAdd(prefs(), incoming, amount, uid, "", "");
    }

    private static void wtxAdd(SharedPreferences sp, boolean incoming, long amount, long uid, String peerAddr, String comment) {
        try {
            final JSONArray arr = new JSONArray(sp.getString("wtx", "[]"));
            final JSONObject o = new JSONObject();
            o.put("peer", peerAddr == null ? "" : peerAddr);
            o.put("comment", comment == null ? "" : comment);
            o.put("id", Long.toHexString(random.nextLong() & 0xffffffffffffL));
            o.put("date", now());
            o.put("in", incoming);
            o.put("amount", amount);
            o.put("uid", uid);
            final JSONArray out = new JSONArray();
            out.put(o);
            for (int i = 0; i < arr.length() && out.length() < 200; i++) out.put(arr.get(i));
            sp.edit().putString("wtx", out.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static long walletBalance() {
        return prefs().getLong("wbal", 0L);
    }

    private static void walletPush(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                org.telegram.ui.Wallet.GramWallet.getInstance(account).updateState(walletState());
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static TL_wallet.TL_walletState walletState() {
        final TL_wallet.TL_walletState s = new TL_wallet.TL_walletState();
        s.backup_enabled = true;
        s.can_export_phrase = false;
        s.can_enable_backup = false;
        s.address = walletAddr();
        try {
            s.public_key = java.security.MessageDigest.getInstance("SHA-256").digest(("bg-pk-" + selfId()).getBytes("UTF-8"));
        } catch (Exception e) {
            s.public_key = new byte[32];
        }
        s.balance = walletBalance();
        return s;
    }

    /** Called by the client when the wallet password has to be set/checked. 0 = ok, 1 = wrong, 2 = not set yet. */
    public static boolean walletPasswordSet() {
        return pwHas(prefs());
    }

    private static String passHash(String p) {
        try {
            final byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(("bg-pass-" + p).getBytes("UTF-8"));
            final StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean walletPasswordCheck(String p) {
        try {
            final SharedPreferences sp = prefs();
            if (!pwHas(sp)) return false;
            final byte[] v = SRPHelper.getVBytes((p == null ? "" : p).getBytes("UTF-8"), pwAlgo(sp));
            return v != null && java.util.Arrays.equals(v, android.util.Base64.decode(sp.getString("pw_v", ""), android.util.Base64.NO_WRAP));
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    // ---------------------------------------------------------------- v61: two-step verification (SRP)

    private static final String SRP_P_HEX = "c71caeb9c6b1c9048e6c522f70f13f73980d40238e3e21c14934d037563d930f48198a0aa7c14058229493d22530f4dbfa336f6e0ac925139543aed44cce7c3720fd51f69458705ac68cd4fe6b6b13abdc9746512969328454f18faf8c595f642477fe96bb2a941d5bcd1d4ac8cc49880708fa9b378e3c4f3a9060bee67cf9a4a4a695811051907e162753b56b0f6b410dba74d8a84b2a14b3144e0ef1284754fd17ed950d5965b4b9dd46582db1178d169c6bc465b0d6ff9ca3928fef5b9ae4e418fc15e83ebea0f87fa9ff5eed70050ded2849f47bf959d956850ce929851f0d8115f635b105ee2e4e15d04b2454bf6f4fadf034b10403119cd8e3b92fcc5b";
    private static final java.util.HashMap<Long, java.math.BigInteger[]> srpSessions = new java.util.HashMap<>();

    private static byte[] srpPBytes() {
        return SRPHelper.getBigIntegerBytes(new java.math.BigInteger(SRP_P_HEX, 16));
    }

    private static boolean pwHas(SharedPreferences sp) {
        return !sp.getString("pw_v", "").isEmpty();
    }

    private static SharedPreferences pwPrefs(int account) {
        final long pend = world().getLong("pwpend_" + account, -1);
        return pend >= 0 ? prefsOf(pend) : prefs();
    }

    private static TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow pwAlgo(SharedPreferences sp) {
        final TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow a = new TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow();
        a.salt1 = android.util.Base64.decode(sp.getString("pw_s1", ""), android.util.Base64.NO_WRAP);
        a.salt2 = android.util.Base64.decode(sp.getString("pw_s2", ""), android.util.Base64.NO_WRAP);
        a.g = sp.getInt("pw_g", 3);
        a.p = srpPBytes();
        return a;
    }

    private static TL_account.Password pwInfo(SharedPreferences sp) {
        final TL_account.TL_password r = new TL_account.TL_password();
        final TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow na = new TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow();
        na.salt1 = new byte[32];
        na.salt2 = new byte[32];
        random.nextBytes(na.salt1);
        random.nextBytes(na.salt2);
        na.g = 3;
        na.p = srpPBytes();
        r.new_algo = na;
        final TLRPC.TL_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000 sa = new TLRPC.TL_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000();
        sa.salt = new byte[8];
        random.nextBytes(sa.salt);
        r.new_secure_algo = sa;
        r.secure_random = new byte[32];
        random.nextBytes(r.secure_random);
        if (pwHas(sp)) {
            r.has_password = true;
            r.flags |= 4;
            r.current_algo = pwAlgo(sp);
            final java.math.BigInteger p = new java.math.BigInteger(1, srpPBytes());
            final java.math.BigInteger g = java.math.BigInteger.valueOf(sp.getInt("pw_g", 3));
            final java.math.BigInteger v = new java.math.BigInteger(1, android.util.Base64.decode(sp.getString("pw_v", ""), android.util.Base64.NO_WRAP));
            final java.math.BigInteger k = new java.math.BigInteger(1, Utilities.computeSHA256(srpPBytes(), SRPHelper.getBigIntegerBytes(g)));
            final byte[] bb = new byte[256];
            random.nextBytes(bb);
            final java.math.BigInteger b = new java.math.BigInteger(1, bb);
            final java.math.BigInteger B = k.multiply(v).add(g.modPow(b, p)).mod(p);
            r.srp_B = SRPHelper.getBigIntegerBytes(B);
            r.srp_id = random.nextLong() & 0x7fffffffffffffffL;
            if (srpSessions.size() > 64) srpSessions.clear();
            srpSessions.put(r.srp_id, new java.math.BigInteger[]{b, B});
            final String h = sp.getString("pw_hint", "");
            if (!h.isEmpty()) {
                r.hint = h;
                r.flags |= 8;
            }
        }
        return r;
    }

    private static boolean pwVerify(SharedPreferences sp, TLRPC.InputCheckPasswordSRP in) {
        if (!pwHas(sp)) return true;
        if (!(in instanceof TLRPC.TL_inputCheckPasswordSRP)) return false;
        try {
            final TLRPC.TL_inputCheckPasswordSRP c = (TLRPC.TL_inputCheckPasswordSRP) in;
            final java.math.BigInteger[] s = srpSessions.get(c.srp_id);
            if (s == null) return false;
            final byte[] pb = srpPBytes();
            final java.math.BigInteger p = new java.math.BigInteger(1, pb);
            final int gi = sp.getInt("pw_g", 3);
            final java.math.BigInteger g = java.math.BigInteger.valueOf(gi);
            final byte[] gBytes = SRPHelper.getBigIntegerBytes(g);
            final java.math.BigInteger v = new java.math.BigInteger(1, android.util.Base64.decode(sp.getString("pw_v", ""), android.util.Base64.NO_WRAP));
            final java.math.BigInteger A = new java.math.BigInteger(1, c.A);
            if (A.signum() <= 0 || A.compareTo(p) >= 0) return false;
            final byte[] aB = SRPHelper.getBigIntegerBytes(A);
            final byte[] bB = SRPHelper.getBigIntegerBytes(s[1]);
            final java.math.BigInteger u = new java.math.BigInteger(1, Utilities.computeSHA256(aB, bB));
            final java.math.BigInteger S = A.multiply(v.modPow(u, p)).mod(p).modPow(s[0], p);
            final byte[] K = Utilities.computeSHA256(SRPHelper.getBigIntegerBytes(S));
            final byte[] ph = Utilities.computeSHA256(pb);
            final byte[] gh = Utilities.computeSHA256(gBytes);
            for (int i = 0; i < ph.length; i++) ph[i] = (byte) (ph[i] ^ gh[i]);
            final byte[] m1 = Utilities.computeSHA256(ph,
                Utilities.computeSHA256(android.util.Base64.decode(sp.getString("pw_s1", ""), android.util.Base64.NO_WRAP)),
                Utilities.computeSHA256(android.util.Base64.decode(sp.getString("pw_s2", ""), android.util.Base64.NO_WRAP)),
                aB, bB, K);
            return java.util.Arrays.equals(m1, c.M1);
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static TLObject answerPassword(int account, TLObject req) {
        if (req instanceof TL_account.getPassword) {
            return pwInfo(pwPrefs(account));
        }
        if (req instanceof TL_account.getPasswordSettings) {
            if (!pwVerify(pwPrefs(account), ((TL_account.getPasswordSettings) req).password)) {
                throw new IllegalStateException("ERR:PASSWORD_HASH_INVALID");
            }
            return new TL_account.passwordSettings();
        }
        if (req instanceof TL_account.getTmpPassword) {
            if (!pwVerify(pwPrefs(account), ((TL_account.getTmpPassword) req).password)) {
                throw new IllegalStateException("ERR:PASSWORD_HASH_INVALID");
            }
            final TL_account.tmpPassword tp = new TL_account.tmpPassword();
            tp.tmp_password = new byte[32];
            random.nextBytes(tp.tmp_password);
            tp.valid_until = now() + 600;
            return tp;
        }
        if (req instanceof TL_account.updatePasswordSettings) {
            final TL_account.updatePasswordSettings q = (TL_account.updatePasswordSettings) req;
            final SharedPreferences sp = prefs();
            if (!pwVerify(sp, q.password)) {
                throw new IllegalStateException("ERR:PASSWORD_HASH_INVALID");
            }
            final TL_account.passwordInputSettings ns = q.new_settings;
            if (ns != null && (ns.flags & 1) != 0) {
                if (ns.new_algo instanceof TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                    && ns.new_password_hash != null && ns.new_password_hash.length > 0) {
                    final TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow na = (TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) ns.new_algo;
                    sp.edit()
                        .putString("pw_v", android.util.Base64.encodeToString(ns.new_password_hash, android.util.Base64.NO_WRAP))
                        .putString("pw_s1", android.util.Base64.encodeToString(na.salt1, android.util.Base64.NO_WRAP))
                        .putString("pw_s2", android.util.Base64.encodeToString(na.salt2, android.util.Base64.NO_WRAP))
                        .putInt("pw_g", na.g)
                        .putString("pw_hint", ns.hint == null ? "" : ns.hint)
                        .apply();
                    log("2fa: password set");
                } else {
                    sp.edit().remove("pw_v").remove("pw_s1").remove("pw_s2").remove("pw_hint").apply();
                    log("2fa: password removed");
                }
            }
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    public static void walletPasswordStore(String p) {
        world().edit().putString("wallet_pass", passHash(p == null ? "" : p)).apply();
    }

    /** Move a wallet collectible back to the Telegram profile (used by GramWallet.depositNFT in offline mode). */
    public static boolean walletMoveBack(int account, String nftAddress) {
        final MyGift m = giftByNft(nftAddress);
        if (m == null) return false;
        m.wallet = false;
        m.wkeep = false;
        saveMyGifts();
        wtxAdd(false, 0, m.uid);
        refreshGifts(account);
        walletPush(account);
        log("wallet: gift " + m.uid + " moved back to profile");
        return true;
    }

    private static TL_wallet.card walletCard(int account) {
        return walletCardOf(account, selfId());
    }

    private static TL_wallet.card walletCardOf(int account, long pid) {
        if (pid != selfId()) {
            return asProfile(pid, () -> walletCardOf(account, pid));
        }
        final TL_wallet.card c = new TL_wallet.card();
        c.address = walletAddrOf(pid);
        final SharedPreferences cp = prefsOf(pid);
        c.balance = cp.getLong("wbal", 0L);
        try {
            final JSONArray arr = new JSONArray(cp.getString("wcard", "[]"));
            final String bg = cp.getString("wcard_bg", "");
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.getJSONObject(i);
                final MyGift m = giftByNft(o.getString("a"));
                if (m == null) continue;
                final TL_wallet.nftItem n = nftOf(account, m);
                if (n == null) continue;
                final TL_wallet.cardSticker cs = new TL_wallet.cardSticker();
                final org.telegram.tgnet.tl.TL_stories.TL_mediaAreaCoordinates co = new org.telegram.tgnet.tl.TL_stories.TL_mediaAreaCoordinates();
                co.x = o.optDouble("x");
                co.y = o.optDouble("y");
                co.w = o.optDouble("w");
                co.h = o.optDouble("h");
                co.rotation = o.optDouble("r");
                co.radius = o.optDouble("rad");
                cs.coordinates = co;
                cs.nft = n;
                c.stickers.add(cs);
                if (o.getString("a").equals(bg)) c.bg_nft_item = n;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return c;
    }

    private static String formatGram(long nano) {
        final String s = String.format(java.util.Locale.US, "%.3f", nano / 1e9);
        return s.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    /** Local GRAM / collectible transfer from the wallet. Returns an error code or null. */
    public static String walletSend(int account, String address, long amount, String comment, TL_wallet.nftItem nft) {
        try {
            final long to = profileByWalletAddr(address);
            if (nft != null) {
                final MyGift m = giftByNft(nft.address);
                if (m == null) return "NFT_NOT_FOUND";
                wtxAdd(prefs(), false, 0, m.uid, address, comment);
                if (to != 0 && to != selfId()) {
                    m.wallet = false;
                    m.wkeep = false;
                    transferGift(account, m, to);
                    return null;
                } else if (to == 0) {
                    myGifts.remove(m);
                }
                saveMyGifts();
                refreshGifts(account);
                walletPush(account);
                return null;
            }
            if (amount <= 0) return "AMOUNT_INVALID";
            final long bal = walletBalance();
            if (bal < amount + 5_000_000L) return "INSUFFICIENT_FUNDS";
            prefs().edit().putLong("wbal", bal - amount - 5_000_000L).apply();
            wtxAdd(prefs(), false, amount, 0, address, comment);
            if (to != 0 && to != selfId()) {
                final SharedPreferences sp = prefsOf(to);
                sp.edit().putLong("wbal", sp.getLong("wbal", 0) + amount).apply();
                wtxAdd(sp, true, amount, 0, walletAddr(), comment);
                final int ra = slotOf(to);
                if (ra >= 0) walletPush(ra);
                final String fromAddr = walletAddr();
                final long fromPid = selfId();
                final Runnable mk = () -> {
                    final Rec rr = add(fromPid, false, "");
                    rr.mkind = "tonx";
                    rr.mx = String.valueOf(amount);
                    rr.mname = fromAddr;
                    rr.mmime = comment == null ? "" : comment;
                    save();
                    if (ra >= 0) deliver(ra, rr, true);
                };
                if (ra >= 0) {
                    post(ra, mk, 400);
                } else {
                    asProfile(to, () -> {
                        mk.run();
                        return 0;
                    });
                }
            }
            if (to != 0) {
                final Rec so = add(to, true, "");
                so.mkind = "tonx";
                so.mx = String.valueOf(amount);
                so.mname = address;
                so.mmime = comment == null ? "" : comment;
                save();
                post(account, () -> deliver(account, so, false), 300);
            }
            walletPush(account);
            log("wallet send " + amount + " nano to " + address + (to != 0 ? " (profile " + to + ")" : ""));
            return null;
        } catch (Exception e) {
            FileLog.e(e);
            return "NULL_ERROR";
        }
    }

    private static TLObject answerWallet(int account, TLObject req) {
        if (req instanceof TLRPC.TL_messages_getSearchResultsPositions) {
            final TLRPC.TL_messages_searchResultsPositions r = new TLRPC.TL_messages_searchResultsPositions();
            r.count = 0;
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getEmojiKeywordsDifference) {
            final TLRPC.TL_messages_getEmojiKeywordsDifference q = (TLRPC.TL_messages_getEmojiKeywordsDifference) req;
            final TLRPC.TL_emojiKeywordsDifference r = new TLRPC.TL_emojiKeywordsDifference();
            r.lang_code = q.lang_code;
            r.from_version = q.from_version;
            r.version = q.from_version;
            return r;
        }

        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_getAlbums) {
            final org.telegram.tgnet.tl.TL_stories.TL_albums r = new org.telegram.tgnet.tl.TL_stories.TL_albums();
            r.albums = new ArrayList<>();
            r.hash = 0;
            return r;
        }
        if (req instanceof TL_wallet.setCardStickers) {
            final TL_wallet.setCardStickers q = (TL_wallet.setCardStickers) req;
            try {
                final JSONArray arr = new JSONArray();
                for (TL_wallet.inputWalletCardSticker s : q.stickers) {
                    final JSONObject o = new JSONObject();
                    o.put("a", s.nft_address);
                    if (s.coordinates != null) {
                        o.put("x", s.coordinates.x);
                        o.put("y", s.coordinates.y);
                        o.put("w", s.coordinates.w);
                        o.put("h", s.coordinates.h);
                        o.put("r", s.coordinates.rotation);
                        o.put("rad", s.coordinates.radius);
                    }
                    arr.put(o);
                }
                prefs().edit().putString("wcard", arr.toString()).putString("wcard_bg", q.bg_nft_address == null ? "" : q.bg_nft_address).apply();
            } catch (Exception e) {
                FileLog.e(e);
            }
            return walletCard(account);
        }
        if (req instanceof TL_wallet.getState) {
            return walletState();
        }
        {
            final TLObject pwr = answerPassword(account, req);
            if (pwr != null) return pwr;
        }
        if (req instanceof TLRPC.TL_messages_getBotCallbackAnswer) {
            final TLRPC.TL_messages_getBotCallbackAnswer q = (TLRPC.TL_messages_getBotCallbackAnswer) req;
            String data = "";
            try {
                data = q.data == null ? "" : new String(q.data, "UTF-8");
            } catch (Exception ignore) {
            }
            final TLRPC.TL_messages_botCallbackAnswer ca = new TLRPC.TL_messages_botCallbackAnswer();
            final String res = fragmentCallback(account, data);
            if (res != null && !res.isEmpty()) {
                ca.message = res;
                ca.flags |= 1;
            }
            ca.cache_time = 0;
            return ca;
        }
        if (req instanceof TL_wallet.getGaslessInfo) {
            final TLRPC.TL_updates u = new TLRPC.TL_updates();
            u.date = now();
            return u;
        }
        if (req instanceof TL_wallet.getExistingWaltBalance) {
            return new TL_wallet.existingBalance();
        }
        if (req instanceof TL_wallet.getCurrencyRates) {
            final TL_wallet.currencyRates cr = new TL_wallet.currencyRates();
            final Object[][] tbl = {
                {"USD", 1.0, "$", true, 2}, {"EUR", 0.92, "€", true, 2}, {"RUB", 80.0, "₽", false, 2},
                {"GBP", 0.79, "£", true, 2}, {"UAH", 41.5, "₴", false, 2}, {"KZT", 520.0, "₸", false, 2},
                {"TRY", 34.0, "₺", true, 2}, {"CNY", 7.2, "¥", true, 2}, {"JPY", 150.0, "¥", true, 0},
                {"INR", 84.0, "₹", true, 2}, {"BRL", 5.5, "R$", true, 2}
            };
            for (Object[] r : tbl) {
                final TL_wallet.currencyRate x = new TL_wallet.currencyRate();
                x.currency = (String) r[0];
                x.rate = (Double) r[1];
                x.symbol = (String) r[2];
                x.symbolLeft = (Boolean) r[3];
                x.exp = (Integer) r[4];
                x.thousandsSeparator = ",";
                x.decimalSeparator = ".";
                cr.rates.add(x);
            }
            return cr;
        }
        if (req instanceof TL_wallet.getUserAddresses) {
            final TL_wallet.getUserAddresses q = (TL_wallet.getUserAddresses) req;
            final TL_wallet.userAddresses r = new TL_wallet.userAddresses();
            final java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
            for (TLRPC.InputUser iu : q.id) {
                if (iu instanceof TLRPC.TL_inputUserSelf) ids.add(selfId());
                else if (iu instanceof TLRPC.TL_inputUser) ids.add(iu.user_id);
            }
            if (q.addresses != null) {
                for (String ad : q.addresses) {
                    final long p = profileByWalletAddr(ad);
                    if (p != 0) ids.add(p);
                }
            }
            for (long p : ids) {
                if (!isProfile(p)) continue;
                final TL_wallet.walletUserAddress wa = new TL_wallet.walletUserAddress();
                wa.user_id = p;
                wa.address = walletAddrOf(p);
                try {
                    wa.public_key = java.security.MessageDigest.getInstance("SHA-256").digest(("bg-pk-" + p).getBytes("UTF-8"));
                } catch (Exception e) {
                    wa.public_key = new byte[32];
                }
                r.addresses.add(wa);
                final TLRPC.User uu = userOf(p);
                if (uu != null) r.users.add(uu);
            }
            return r;
        }
        if (req instanceof TL_wallet.getNfts) {
            final TL_wallet.nftItems r = new TL_wallet.nftItems();
            for (MyGift m : myGifts) {
                if (!m.wallet || m.chat != 0) continue;
                final TL_wallet.nftItem n = nftOf(account, m);
                if (n != null) r.items.add(n);
            }
            return r;
        }
        if (req instanceof TL_wallet.getTransactions || req instanceof TL_wallet.getTransactionsByIDs || req instanceof TL_wallet.getTransactionsByMsgHash) {
            final TL_wallet.walletTransactions r = new TL_wallet.walletTransactions();
            r.balance = walletBalance();
            if (req instanceof TL_wallet.getTransactions) {
                try {
                    final JSONArray arr = new JSONArray(prefs().getString("wtx", "[]"));
                    for (int i = 0; i < arr.length(); i++) {
                        final JSONObject o = arr.getJSONObject(i);
                        final TL_wallet.walletTransaction t = new TL_wallet.walletTransaction();
                        t.id = o.getString("id");
                        t.incoming = o.optBoolean("in", true);
                        t.amount = o.optLong("amount", 0);
                        t.fee = 0;
                        t.date = o.getInt("date");
                        t.tx_hash = o.getString("id") + o.getString("id");
                        final String paddr = o.optString("peer", "");
                        if (!paddr.isEmpty()) {
                            final TL_wallet.walletTransactionPeerAddress pa = new TL_wallet.walletTransactionPeerAddress();
                            pa.address = paddr;
                            t.peer = pa;
                            final String cm = o.optString("comment", "");
                            if (!cm.isEmpty()) t.comment = cm;
                        } else {
                            final TL_wallet.walletTransactionPeerTelegramGift pg = new TL_wallet.walletTransactionPeerTelegramGift();
                            pg.own_profile = true;
                            t.peer = pg;
                        }
                        final long uid = o.optLong("uid", 0);
                        if (uid != 0) {
                            for (MyGift m : myGifts) {
                                if (m.uid == uid) {
                                    t.nft = nftOf(account, m);
                                    break;
                                }
                            }
                        }
                        r.transactions.add(t);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TL_stars.withdrawStarGift) {
            final TL_stars.withdrawStarGift q = (TL_stars.withdrawStarGift) req;
            final MyGift m = giftByInput(q.stargift);
            if (m == null || !m.unique) throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
            m.wallet = true;
            m.wkeep = q.keep_on_profile;
            saveMyGifts();
            wtxAdd(true, 0, m.uid);
            refreshGifts(account);
            walletPush(account);
            log("wallet: gift " + m.uid + " moved to wallet keep=" + q.keep_on_profile);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TL_stars.depositStarGift) {
            final TL_stars.depositStarGift q = (TL_stars.depositStarGift) req;
            MyGift found = null;
            for (MyGift m : myGifts) {
                if (m.wallet && q.slug != null && q.slug.equals(
                        (defById(m.def) == null ? "" : defById(m.def).title.replace(" ", "")) + "-" + m.num)) found = m;
            }
            if (found == null) throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
            final TL_stars.starGiftDepositPayload p = new TL_stars.starGiftDepositPayload();
            p.nft_address = nftAddr(found.uid);
            p.payload = new byte[]{1};
            p.amount = 0;
            return p;
        }
        return null;
    }

    private static TLObject answerExtras57(int account, TLObject req) {
        if (req instanceof TLRPC.TL_upload_getFile) {
            final TLRPC.TL_upload_getFile q = (TLRPC.TL_upload_getFile) req;
            final File f = fileForLocation(account, q.location);
            if (f != null && q.offset == 0 && getFileLogs++ < 60) {
                log("getFile ok " + q.location.getClass().getSimpleName() + " " + f.getName() + " size=" + f.length());
            }
            if (f == null) {
                log("getFile: no source for " + q.location.getClass().getSimpleName());
                throw new IllegalStateException("ERR:LOCATION_INVALID");
            }
            try {
                final long len = f.length();
                final int n = (int) Math.max(0, Math.min(q.limit, len - q.offset));
                final byte[] data = new byte[n];
                if (n > 0) {
                    try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                        raf.seek(q.offset);
                        raf.readFully(data);
                    }
                }
                final TLRPC.TL_upload_file r = new TLRPC.TL_upload_file();
                r.type = new TLRPC.TL_storage_fileUnknown();
                r.mtime = now();
                r.bytes = new org.telegram.tgnet.NativeByteBuffer(Math.max(1, n));
                r.bytes.writeBytes(data);
                r.bytes.position(0);
                r.bytes.limit(n);
                return r;
            } catch (Throwable t) {
                log("getFile failed: " + t);
                throw new IllegalStateException("ERR:LOCATION_INVALID");
            }
        }
        if (req instanceof TL_account.getPaidMessagesRevenue) {
            final TL_account.paidMessagesRevenue pr = new TL_account.paidMessagesRevenue();
            pr.stars_amount = 0;
            return pr;
        }
        if (req instanceof TL_account.toggleNoPaidMessagesException) {
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TL_account.getGlobalPrivacySettings || req instanceof TL_account.setGlobalPrivacySettings) {
            if (req instanceof TL_account.setGlobalPrivacySettings) {
                final TLRPC.GlobalPrivacySettings g = ((TL_account.setGlobalPrivacySettings) req).settings;
                final android.content.SharedPreferences.Editor ed = prefs().edit();
                ed.putBoolean("gps_archive", g.archive_and_mute_new_noncontact_peers);
                ed.putBoolean("gps_unmuted", g.keep_archived_unmuted);
                ed.putBoolean("gps_folders", g.keep_archived_folders);
                ed.putBoolean("gps_marks", g.hide_read_marks);
                ed.putBoolean("gps_premium", g.new_noncontact_peers_require_premium);
                ed.putBoolean("gps_gifts", g.display_gifts_button);
                ed.putLong("paid_price", Math.max(0, g.noncontact_peers_paid_stars));
                ed.apply();
                log("privacy: paid messages price = " + Math.max(0, g.noncontact_peers_paid_stars));
            }
            final TLRPC.TL_globalPrivacySettings gs = new TLRPC.TL_globalPrivacySettings();
            gs.archive_and_mute_new_noncontact_peers = prefs().getBoolean("gps_archive", false);
            gs.keep_archived_unmuted = prefs().getBoolean("gps_unmuted", false);
            gs.keep_archived_folders = prefs().getBoolean("gps_folders", false);
            gs.hide_read_marks = prefs().getBoolean("gps_marks", false);
            gs.new_noncontact_peers_require_premium = prefs().getBoolean("gps_premium", false);
            gs.display_gifts_button = prefs().getBoolean("gps_gifts", false);
            gs.noncontact_peers_paid_stars = prefs().getLong("paid_price", 0);
            if (gs.noncontact_peers_paid_stars > 0) gs.flags |= 32;
            return gs;
        }
        if (req instanceof TL_account.getChatThemes) {
            return chatThemes();
        }
        if (req instanceof TL_account.getWallPapers) {
            return wallPapers();
        }
        if (req instanceof TL_account.Tl_getUniqueGiftChatThemes) {
            final TL_account.Tl_chatThemes ct = new TL_account.Tl_chatThemes();
            ct.hash = 1;
            ct.themes = new ArrayList<>();
            ct.chats = new ArrayList<>();
            ct.users = new ArrayList<>();
            return ct;
        }
        if (req instanceof TLRPC.TL_messages_setChatTheme) {
            final TLRPC.TL_messages_setChatTheme q = (TLRPC.TL_messages_setChatTheme) req;
            final long to = toId(q.peer);
            final String em = q.theme instanceof TLRPC.Tl_inputChatTheme ? ((TLRPC.Tl_inputChatTheme) q.theme).emoticon : "";
            if (em == null || em.isEmpty()) {
                prefs().edit().remove("ct_" + to).apply();
            } else {
                prefs().edit().putString("ct_" + to, em).apply();
            }
            log("chat theme " + to + " = " + em);
            return emptyUpd();
        }
        if (req instanceof TLRPC.TL_messages_setChatWallPaper) {
            final TLRPC.TL_messages_setChatWallPaper q = (TLRPC.TL_messages_setChatWallPaper) req;
            final long to = toId(q.peer);
            try {
                if (q.revert || (q.wallpaper == null && q.settings == null)) {
                    prefs().edit().remove("cw_" + to).apply();
                } else if (q.wallpaper instanceof TLRPC.TL_inputWallPaper && wpFiles().has(String.valueOf(((TLRPC.TL_inputWallPaper) q.wallpaper).id))) {
                    final long wid = ((TLRPC.TL_inputWallPaper) q.wallpaper).id;
                    final JSONObject o = new JSONObject(wpFiles().getString(String.valueOf(wid)));
                    o.put("id", wid);
                    if (q.settings != null) {
                        o.put("blur", q.settings.blur);
                        o.put("motion", q.settings.motion);
                    }
                    prefs().edit().putString("cw_" + to, o.toString()).apply();
                } else if (q.settings != null) {
                    final JSONObject o = new JSONObject();
                    o.put("id", q.wallpaper instanceof TLRPC.TL_inputWallPaperNoFile ? ((TLRPC.TL_inputWallPaperNoFile) q.wallpaper).id : 9300000000L);
                    o.put("c1", q.settings.background_color);
                    o.put("c2", q.settings.second_background_color);
                    o.put("c3", q.settings.third_background_color);
                    o.put("c4", q.settings.fourth_background_color);
                    o.put("rot", q.settings.rotation);
                    o.put("dark", false);
                    prefs().edit().putString("cw_" + to, o.toString()).apply();
                }
            } catch (Throwable t) {
                log("wallpaper save failed: " + t);
            }
            log("chat wallpaper " + to);
            return emptyUpd();
        }
        if (req instanceof TL_account.uploadWallPaper) {
            final TL_account.uploadWallPaper q = (TL_account.uploadWallPaper) req;
            try {
                final String nm = "wallpaper_" + (random.nextInt() & 0xffff) + ".jpg";
                final File got = assemble(q.file.id, Math.max(1, q.file.parts), nm);
                if (got == null || !got.exists()) throw new IllegalStateException("ERR:WALLPAPER_FILE_INVALID");
                final File keep = new File(dir(), "wp_" + got.getName());
                copyFile(got, keep);
                final long wid = 9500000000L + (random.nextLong() & 0xffffffL);
                final JSONObject o = new JSONObject();
                o.put("f", keep.getAbsolutePath());
                o.put("mime", q.mime_type == null ? "image/jpeg" : q.mime_type);
                final JSONObject all = wpFiles();
                all.put(String.valueOf(wid), o);
                world().edit().putString("wpfiles", all.toString()).apply();
                o.put("id", wid);
                prefs().edit().putString("cw_tmp", o.toString()).apply();
                final TLRPC.WallPaper wp = wallOfJson(o);
                if (wp != null) return wp;
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                log("uploadWallPaper failed: " + t);
            }
            return null;
        }
        if (req instanceof TL_account.installWallPaper || req instanceof TL_account.saveWallPaper) {
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_messages_uploadMedia) {
            final TLRPC.TL_messages_uploadMedia q = (TLRPC.TL_messages_uploadMedia) req;
            if (q.media instanceof TLRPC.TL_inputMediaUploadedDocument && q.media.file!=null) {
                for (TLRPC.DocumentAttribute a:q.media.attributes) if (a instanceof TLRPC.TL_documentAttributeVideo) {
                    Rec tmp=mediaRec(selfId(),q.media,"");
                    records.remove(tmp); save();
                    if (tmp.mpath.isEmpty()) throw failure("MEDIA_EMPTY");
                    stagedVideo.put(tmp.mid,tmp);
                    return build(tmp,false).media;
                }
            }
            if (q.media instanceof TLRPC.TL_inputMediaUploadedDocument && q.media.file != null) {
                try {
                    String fname = "audio.mp3";
                    int dur = 0;
                    String title = "";
                    String perf = "";
                    for (TLRPC.DocumentAttribute at : q.media.attributes) {
                        if (at instanceof TLRPC.TL_documentAttributeFilename && at.file_name != null) fname = at.file_name;
                        if (at instanceof TLRPC.TL_documentAttributeAudio) {
                            dur = (int) ((TLRPC.TL_documentAttributeAudio) at).duration;
                            if (((TLRPC.TL_documentAttributeAudio) at).title != null) title = ((TLRPC.TL_documentAttributeAudio) at).title;
                            if (((TLRPC.TL_documentAttributeAudio) at).performer != null) perf = ((TLRPC.TL_documentAttributeAudio) at).performer;
                        }
                    }
                    final File got = assemble(q.media.file.id, Math.max(1, q.media.file.parts), fname);
                    if (got != null && got.exists()) {
                        final JSONObject o = new JSONObject();
                        final long did = 8000000000000L + (random.nextLong() & 0xffffffffL);
                        o.put("id", did);
                        o.put("path", got.getAbsolutePath());
                        o.put("name", fname);
                        o.put("mime", q.media.mime_type == null ? "audio/mpeg" : q.media.mime_type);
                        o.put("dur", dur);
                        o.put("title", title);
                        o.put("perf", perf);
                        uploadedMusic.put(did, o);
                        final TLRPC.TL_messageMediaDocument mm = new TLRPC.TL_messageMediaDocument();
                        mm.flags = 1;
                        mm.document = musicDoc(o);
                        return mm;
                    }
                } catch (Throwable t) {
                    log("uploadMedia failed: " + t);
                }
            }
            return null;
        }
        if (req instanceof TLRPC.TL_account_saveMusic) {
            final TLRPC.TL_account_saveMusic q = (TLRPC.TL_account_saveMusic) req;
            try {
                final long did = q.id.id;
                final JSONArray old = musicOf(selfId());
                final ArrayList<JSONObject> l = new ArrayList<>();
                JSONObject me = null;
                for (int i = 0; i < old.length(); i++) {
                    final JSONObject o = old.getJSONObject(i);
                    if (o.getLong("id") == did) me = o;
                    else l.add(o);
                }
                if (!q.unsave) {
                    if (me == null) me = uploadedMusic.get(did);
                    if (me == null) {
                        for (Rec r : records) {
                            if (r.mid == did && r.mpath != null && !r.mpath.isEmpty()) {
                                me = musicEntry(r);
                                break;
                            }
                        }
                    }
                    if (me == null) throw new IllegalStateException("ERR:DOCUMENT_INVALID");
                    int at = 0;
                    if (q.after_id != null) {
                        for (int i = 0; i < l.size(); i++) {
                            if (l.get(i).getLong("id") == q.after_id.id) at = i + 1;
                        }
                    }
                    l.add(at, me);
                }
                final JSONArray out = new JSONArray();
                for (JSONObject o : l) out.put(o);
                prefs().edit().putString("music", out.toString()).apply();
                log("profile music " + (q.unsave ? "removed " : "saved ") + did + " total=" + l.size());
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                log("saveMusic failed: " + t);
            }
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_getSavedMusic || req instanceof TL_account.getSavedMusicByID) {
            final long uid = inputUserId(req instanceof TLRPC.TL_getSavedMusic ? ((TLRPC.TL_getSavedMusic) req).id : ((TL_account.getSavedMusicByID) req).id);
            final JSONArray a = musicOf(uid);
            final TLRPC.TL_savedMusic r = new TLRPC.TL_savedMusic();
            r.count = a.length();
            try {
                if (req instanceof TLRPC.TL_getSavedMusic) {
                    final int off = ((TLRPC.TL_getSavedMusic) req).offset;
                    final int lim = ((TLRPC.TL_getSavedMusic) req).limit;
                    for (int i = off; i < a.length() && r.documents.size() < Math.max(1, lim); i++) {
                        r.documents.add(musicDoc(a.getJSONObject(i)));
                    }
                } else {
                    for (TLRPC.InputDocument idc : ((TL_account.getSavedMusicByID) req).documents) {
                        for (int i = 0; i < a.length(); i++) {
                            if (a.getJSONObject(i).getLong("id") == idc.id) r.documents.add(musicDoc(a.getJSONObject(i)));
                        }
                    }
                }
            } catch (Throwable t) {
                log("getSavedMusic failed: " + t);
            }
            return r;
        }
        if (req instanceof TL_account.getSavedMusicIds) {
            final TL_account.TL_savedMusicIds r = new TL_account.TL_savedMusicIds();
            try {
                final JSONArray a = musicOf(selfId());
                for (int i = 0; i < a.length(); i++) r.ids.add(a.getJSONObject(i).getLong("id"));
            } catch (Throwable t) {
                log("getSavedMusicIds failed: " + t);
            }
            return r;
        }
        return null;
    }

    private static TLObject answer(int account, TLObject req) {
        load();
        aucTick();
        offersTick(account);
        unameSweep();
        settleAuctions();
        final String name = req.getClass().getSimpleName();

        try {
            TLObject result = joinRequests(account, req);
            if (result == null) result = channelHistory(account,req);
            if (result == null) result = communities(account, req);
            if (result == null) result = ballots(account, req);
            if (result == null) result = scopedStoryAction(account, req);
            if (result == null && name.contains("BusinessChatLink")) result = businessLinks(account,req);
            if (result == null) result = business(account, req);
            if (result != null) return result;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            FileLog.e(e);
            throw new IllegalStateException("ERR:LOCAL_DATA_INVALID");
        }
        final TLObject xw = answerWallet(account, req);
        if (xw != null) return xw;
        final TLObject x57 = answerExtras57(account, req);
        if (x57 != null) {
            return x57;
        }
        final TLObject stkRes = answerStickers(account, req);
        if (stkRes != null) {
            return stkRes;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_account.getWebPagePreview) {
            final org.telegram.tgnet.tl.TL_account.webPagePreview wp = new org.telegram.tgnet.tl.TL_account.webPagePreview();
            final TLRPC.MessageMedia pm = webPageMedia(account, ((org.telegram.tgnet.tl.TL_account.getWebPagePreview) req).message);
            wp.media = pm != null ? pm : new TLRPC.TL_messageMediaEmpty();
            addUsers(wp.users, account);
            return wp;
        }
        if (req instanceof TLRPC.TL_messages_getMessages) {
            final TLRPC.TL_messages_messages gm = new TLRPC.TL_messages_messages();
            for (int gid : ((TLRPC.TL_messages_getMessages) req).id) {
                for (Rec gr : records) {
                    if (gr.id == gid) {
                        final TLRPC.Message gmsg = build(gr, false);
                        if (gmsg != null) gm.messages.add(gmsg);
                        break;
                    }
                }
            }
            gm.count = gm.messages.size();
            addUsers(gm.users, account);
            addChats(gm.chats);
            return gm;
        }
        final TLObject chatRes = answerChat(account, req);
        if (chatRes != null) {
            return chatRes;
        }
        final TLObject marketRes = answerMarket(account, req);
        if (marketRes != null) {
            return marketRes;
        }
        final TLObject aucRes = answerAuction(account, req);
        if (aucRes != null) {
            return aucRes;
        }
        final TLObject storyRes = answerStory(account, req);
        if (storyRes != null) {
            return storyRes;
        }
        if (req instanceof TLRPC.TL_auth_sendCode) {
            final String phone = ((TLRPC.TL_auth_sendCode) req).phone_number;
            final String digits = phone == null ? "" : phone.replaceAll("[^0-9]", "");
            world().edit().putString("pend_" + account, digits).apply();
            final TLRPC.TL_auth_sentCode sent = new TLRPC.TL_auth_sentCode();
            sent.type = new TLRPC.TL_auth_sentCodeTypeApp();
            sent.type.length = CODE.length();
            sent.phone_code_hash = "buttergram";
            return sent;
        }
        if (req instanceof TLRPC.TL_auth_signIn) {
            final TLRPC.TL_auth_signIn si = (TLRPC.TL_auth_signIn) req;
            String code = si.phone_code;
            if (code == null && si.email_verification instanceof TLRPC.TL_emailVerificationCode) {
                code = ((TLRPC.TL_emailVerificationCode) si.email_verification).code;
            }
            if (!CODE.equals(code)) {
                throw new IllegalStateException("ERR:PHONE_CODE_INVALID");
            }
            final String pend = world().getString("pend_" + account, "");
            final long pid = pend.isEmpty() ? activeProfile() : profileFor(pend);
            if (pwHas(prefsOf(pid))) {
                world().edit().putLong("pwpend_" + account, pid).apply();
                log("2fa: login needs password, slot " + account + " profile " + pid);
                throw new IllegalStateException("ERR:SESSION_PASSWORD_NEEDED");
            }
            world().edit().putLong("slot_" + account, pid).apply();
            log("login slot " + account + " -> profile " + pid + " (pend=" + pend + ")");
            enter(account);
            final TLRPC.TL_auth_authorization a = new TLRPC.TL_auth_authorization();
            a.user = self(account);
            prefs().edit().putBoolean("logged_in", true).apply();
            welcome(account);
            return a;
        }
        if (req instanceof TLRPC.TL_auth_checkPassword) {
            final long pid = world().getLong("pwpend_" + account, -1);
            if (pid < 0) throw new IllegalStateException("ERR:PASSWORD_HASH_INVALID");
            if (!pwVerify(prefsOf(pid), ((TLRPC.TL_auth_checkPassword) req).password)) {
                throw new IllegalStateException("ERR:PASSWORD_HASH_INVALID");
            }
            world().edit().remove("pwpend_" + account).putLong("slot_" + account, pid).apply();
            log("login slot " + account + " -> profile " + pid + " (2fa)");
            enter(account);
            final TLRPC.TL_auth_authorization a = new TLRPC.TL_auth_authorization();
            a.user = self(account);
            prefs().edit().putBoolean("logged_in", true).apply();
            welcome(account);
            return a;
        }
        if (req instanceof TLRPC.TL_auth_logOut) {
            prefs().edit().putBoolean("logged_in", false).apply();
            return new TLRPC.TL_auth_loggedOut();
        }
        if (req instanceof TLRPC.TL_auth_resendCode) {
            final TLRPC.TL_auth_sentCode sent = new TLRPC.TL_auth_sentCode();
            sent.type = new TLRPC.TL_auth_sentCodeTypeApp();
            sent.type.length = CODE.length();
            sent.phone_code_hash = "buttergram";
            return sent;
        }
        if (req instanceof TLRPC.TL_updates_getState) {
            return state();
        }
        if (req instanceof TLRPC.TL_updates_getDifference) {
            final TLRPC.TL_updates_differenceEmpty d = new TLRPC.TL_updates_differenceEmpty();
            d.date = now();
            d.seq = 0;
            return d;
        }
        if (req instanceof TLRPC.TL_messages_getDialogs) {
            final TLRPC.TL_messages_dialogs r = new TLRPC.TL_messages_dialogs();
            final TLRPC.TL_messages_getDialogs q = (TLRPC.TL_messages_getDialogs) req;
            if (q.offset_date == 0 && q.offset_id == 0 && q.folder_id == 0) {
                final ArrayList<Long> peers = new ArrayList<>();
                peers.add(selfId());
                peers.add(SYS_ID);
                peers.add(BOT_ID);
                peers.add(FATHER_ID);
                peers.add(STICKERS_ID);
                peers.add(FRAGMENT_ID);
                for (Person pp : persons) {
                    peers.add(pp.id);
                }
                for (long pid : peers) {
                    final Rec last = lastOf(pid);
                    if (last == null && pid != BOT_ID && pid != FATHER_ID && pid != FRAGMENT_ID) {
                        continue;
                    }
                    r.dialogs.add(dialog(pid));
                    if (last != null) {
                        r.messages.add(build(last, false));
                    }
                }
                for (Chat cc : chats) {
                    final Rec last = lastOf(-cc.id);
                    r.dialogs.add(dialog(-cc.id));
                    if (last != null) {
                        r.messages.add(build(last, false));
                    }
                }
                addChats(r.chats);
                addUsers(r.users, account);
            }
            r.count = r.dialogs.size();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getPeerDialogs) {
            final TLRPC.TL_messages_peerDialogs r = new TLRPC.TL_messages_peerDialogs();
            final TLRPC.TL_messages_getPeerDialogs gq = (TLRPC.TL_messages_getPeerDialogs) req;
            for (TLRPC.TL_inputDialogPeer ip : peerList(gq)) {
                final long pid = ip.peer instanceof TLRPC.TL_inputPeerUser || ip.peer instanceof TLRPC.TL_inputPeerSelf || ip.peer instanceof TLRPC.TL_inputPeerChannel ? toId(ip.peer) : 0;
                if (pid < 0 ? chatById(-pid) == null : pid != selfId() && userOf(pid) == null) {
                    continue;
                }
                final Rec last = lastOf(pid);
                r.dialogs.add(dialog(pid));
                if (last != null) {
                    r.messages.add(build(last, false));
                }
            }
            addChats(r.chats);
            addUsers(r.users, account);
            r.state = state();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getHistory) {
            final TLRPC.TL_messages_getHistory q = (TLRPC.TL_messages_getHistory) req;
            final TLRPC.TL_messages_messages r = new TLRPC.TL_messages_messages();
            final int limit = q.limit <= 0 ? 20 : q.limit;
            final long hp = q.peer instanceof TLRPC.TL_inputPeerUser || q.peer instanceof TLRPC.TL_inputPeerSelf || q.peer instanceof TLRPC.TL_inputPeerChannel ? toId(q.peer) : 0;
            int total = 0;
            for (int i = records.size() - 1; i >= 0; i--) {
                final Rec rec = records.get(i);
                if (rec.peer != hp) {
                    continue;
                }
                total++;
                if (r.messages.size() >= limit || q.offset_id != 0 && rec.id >= q.offset_id) {
                    continue;
                }
                r.messages.add(build(rec, false));
            }
            addUsers(r.users, account);
            addChats(r.chats);
            r.count = total;
            if (hp < 0) {
                final TLRPC.TL_messages_channelMessages cm = new TLRPC.TL_messages_channelMessages();
                cm.messages.addAll(r.messages);
                cm.users.addAll(r.users);
                cm.chats.addAll(r.chats);
                cm.count = total;
                final Chat hc = chatById(-hp);
                cm.pts = hc == null ? 1 : hc.pts;
                return cm;
            }
            return r;
        }
        if (req instanceof TLRPC.TL_upload_saveFilePart) {
            final TLRPC.TL_upload_saveFilePart q = (TLRPC.TL_upload_saveFilePart) req;
            savePart(q.file_id, q.file_part, q.bytes);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_upload_saveBigFilePart) {
            final TLRPC.TL_upload_saveBigFilePart q = (TLRPC.TL_upload_saveBigFilePart) req;
            savePart(q.file_id, q.file_part, q.bytes);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_messages_sendMedia) {
            final TLRPC.TL_messages_sendMedia q = (TLRPC.TL_messages_sendMedia) req;
            final long to = toId(q.peer);
            checkPost(to);
            validatePost(to, q.reply_to, q.media);
            final long paidNowM = paidCheck(account, to, q.allow_paid_stars);
            final Rec mine = q.media instanceof TLRPC.TL_inputMediaPoll ? newPoll(to, (TLRPC.TL_inputMediaPoll) q.media) : mediaRec(to, q.media, q.message);
            setThread(mine, q.reply_to);
            mine.paid = paidNowM;
            if (to < 0) {
                return chanSent(account, mine, q.random_id);
            }
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            final TL_update.TL_updateMessageID uid = new TL_update.TL_updateMessageID();
            uid.id = mine.id;
            uid.random_id = q.random_id;
            upd.updates.add(uid);
            final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
            un.message = build(mine, false);
            un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
            un.pts_count = 1;
            upd.updates.add(un);
            addUsers(upd.users, account);
            upd.date = now();
            upd.seq = 0;
            afterMedia(account, mine);
            return upd;
        }
        if (req instanceof TLRPC.TL_messages_sendMultiMedia) {
            final TLRPC.TL_messages_sendMultiMedia q = (TLRPC.TL_messages_sendMultiMedia) req;
            final long to = toId(q.peer);
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            checkPost(to);
            for (TLRPC.TL_inputSingleMedia sm : q.multi_media) validatePost(to, q.reply_to, sm.media);
            for (TLRPC.TL_inputSingleMedia sm : q.multi_media) {
                final Rec mine = mediaRec(to, sm.media, sm.message);
                setThread(mine, q.reply_to);
                if (to < 0) {
                    TLRPC.TL_updates one = (TLRPC.TL_updates) chanSent(account, mine, sm.random_id);
                    upd.updates.addAll(one.updates);
                    if (upd.chats.isEmpty()) upd.chats.addAll(one.chats);
                    continue;
                }
                final TL_update.TL_updateMessageID uid = new TL_update.TL_updateMessageID();
                uid.id = mine.id;
                uid.random_id = sm.random_id;
                upd.updates.add(uid);
                final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
                un.message = build(mine, false);
                un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1 + upd.updates.size() / 2;
                un.pts_count = 1;
                upd.updates.add(un);
                afterMedia(account, mine);
            }
            addUsers(upd.users, account);
            upd.date = now();
            upd.seq = 0;
            return upd;
        }
        if (req instanceof TLRPC.TL_messages_sendMessage) {
            final TLRPC.TL_messages_sendMessage q = (TLRPC.TL_messages_sendMessage) req;
            final long to = toId(q.peer);
            checkPost(to);
            validatePost(to, q.reply_to, null);
            final long paidNow = paidCheck(account, to, q.allow_paid_stars);
            final Rec mine = add(to, true, q.message == null ? "" : q.message);
            setThread(mine, q.reply_to);
            mine.paid = paidNow;
            if (to < 0) {
                return chanSent(account, mine, q.random_id);
            }
            final TLRPC.TL_updateShortSentMessage r = new TLRPC.TL_updateShortSentMessage();
            r.out = true;
            r.flags = 2;
            r.id = mine.id;
            r.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
            r.pts_count = 1;
            r.date = mine.date;
            final java.util.ArrayList<TLRPC.MessageEntity> le = linkEntities(mine.text);
            if (!le.isEmpty()) {
                r.entities = le;
                r.flags |= 128;
            }
            final TLRPC.MessageMedia sentWm = webPageMedia(account, mine.text);
            if (sentWm != null) {
                r.media = sentWm;
                r.flags |= 512;
            }
            if (to == BOT_ID) {
                handleCommand(account, mine.text);
            } else if (to == FATHER_ID) {
                fatherCommand(account, mine.text);
            } else if (to == STICKERS_ID) {
                stickersCommand(account, mine.text);
            } else if (to == FRAGMENT_ID) {
                fragmentCommand(account, mine.text);
            } else if (personById(to) != null) {
                personReply(account, personById(to), mine.text);
            } else if (isOtherProfile(to)) {
                crossSend(account, mine);
            }
            return r;
        }
        if (req instanceof TLRPC.TL_messages_readHistory) {
            final TLRPC.TL_messages_affectedMessages r = new TLRPC.TL_messages_affectedMessages();
            r.pts = MessagesStorage.getInstance(account).getLastPtsValue();
            r.pts_count = 0;
            return r;
        }
        if (req instanceof TLRPC.TL_users_getUsers) {
            final org.telegram.tgnet.Vector<TLRPC.User> v = new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize);
            for (TLRPC.InputUser iu : ((TLRPC.TL_users_getUsers) req).id) {
                if (iu instanceof TLRPC.TL_inputUserSelf || (iu instanceof TLRPC.TL_inputUser && iu.user_id == selfId())) {
                    v.objects.add(self(account));
                } else if (iu instanceof TLRPC.TL_inputUser) {
                    final TLRPC.User u = userOf(iu.user_id);
                    if (u != null) v.objects.add(u);
                }
            }
            return v;
        }
        if (req instanceof TLRPC.TL_users_getFullUser) {
            final TLRPC.InputUser iu = ((TLRPC.TL_users_getFullUser) req).id;
            final boolean isSelf = !(iu instanceof TLRPC.TL_inputUser) || iu.user_id == selfId() || iu.user_id == UserConfig.getInstance(account).getClientUserId();
            final TLRPC.User u = isSelf ? self(account) : userOf(iu.user_id);
            if (u == null) {
                throw new IllegalStateException("ERR:USER_ID_INVALID");
            }
            final long uid = u.id;
            final TLRPC.TL_users_userFull r = new TLRPC.TL_users_userFull();
            final TLRPC.TL_userFull f = new TLRPC.TL_userFull();
            f.id = uid;
            f.user = u;
            businessProfile(f, uid);
            if (isSelf || isOtherProfile(uid)) {
                long viewer = selfId();
                f.stories = inStories(uid, () -> myPeerStories(viewer));
                f.flags |= 1 << 25;
            }
            final Person pp = personById(uid);
            if (uid == BOT_ID) {
                f.about = "Студия подарков и верификаций ButterGram. Откройте мини-приложение кнопкой «Studio» или напишите /help";
            } else if (uid == SYS_ID) {
                f.about = "Служебные уведомления Telegram";
            } else if (uid == FATHER_ID) {
                f.about = "BotFather — бот, который помогает создавать и настраивать ботов.";
            } else if (uid == FRAGMENT_ID) {
                f.about = "Fragment — управление коллекционными username: продажа, покупка, офферы, передача.";
            } else if (uid == STICKERS_ID) {
                f.about = "Создание наборов стикеров и эмодзи. Напишите /newpack или /newemojipack.";
            } else if (pp != null) {
                f.about = pp.about;
            } else if (isOtherProfile(uid)) {
                f.about = prefsOf(uid).getString("about", "");
            } else {
                f.about = prefs().getString("about", "");
            }
            f.flags |= 2;
            if (!isSelf && isOtherProfile(uid)) {
                final TLRPC.TL_photo ph = avatarPhoto(uid);
                if (ph != null) {
                    f.profile_photo = ph;
                    f.flags |= 4;
                }
            }
            if (u.bot) {
                final org.telegram.tgnet.tl.TL_bots.TL_botInfo bi = uid == BOT_ID ? botInfo() : plainBotInfo(uid, f.about);
                f.bot_info = bi;
                f.flags |= 8;
            }
            final Badge activeBadge = isSelf ? badgeById(prefs().getLong("badge", 0)) : null;
            if (activeBadge != null) {
                final org.telegram.tgnet.tl.TL_bots.BotVerification bv = new org.telegram.tgnet.tl.TL_bots.BotVerification();
                bv.bot_id = BOT_ID;
                bv.icon = activeBadge.id;
                bv.description = new TLRPC.TL_textWithEntities();
                bv.description.text = activeBadge.desc;
                f.bot_verification = bv;
                f.flags2 |= (1 << 17);
            }
            if (f.bot_verification == null) {
                f.bot_verification = verOf(uid);
                if (f.bot_verification != null) f.flags2 |= (1 << 17);
            }
            if (u.send_paid_messages_stars > 0) {
                f.send_paid_messages_stars = u.send_paid_messages_stars;
                f.flags2 |= (1 << 14);
            }
            if (uid == selfId() || isProfile(uid)) {
                f.wallet_card = walletCardOf(account, uid);
                f.flags2 |= (1 << 19);
            }
            final TLRPC.Document pm57 = firstMusic(uid);
            if (pm57 != null) {
                f.saved_music = pm57;
                f.flags2 |= (1 << 21);
            }
            final String cth = prefs().getString("ct_" + uid, "");
            if (!cth.isEmpty()) {
                f.theme = TLRPC.ChatTheme.ofEmoticon(cth);
                f.flags |= (1 << 15);
            }
            final TLRPC.WallPaper cwp = wallOf(uid);
            if (cwp != null) {
                f.wallpaper = cwp;
                f.flags |= (1 << 24);
            }
            f.notify_settings = new TLRPC.TL_peerNotifySettings();
            f.settings = new TLRPC.TL_peerSettings();
            f.stargifts_count = isSelf ? selfGiftCount() : isOtherProfile(uid) ? asProfile(uid, () -> {
                int n = 0;
                for (MyGift mg : myGifts) {
                    if (!mg.unsaved) n++;
                }
                return n;
            }) : 0;
            f.flags2 |= (1 << 18);
            log("getFullUser " + uid + " gifts=" + f.stargifts_count);
            r.full_user = f;
            r.users.add(u);
            return r;
        }
        if (req instanceof TLRPC.TL_contacts_getContacts) {
            final TLRPC.TL_contacts_contacts r = new TLRPC.TL_contacts_contacts();
            final ArrayList<Long> ids = new ArrayList<>();
            ids.add(BOT_ID);
            ids.add(FATHER_ID);
            ids.add(STICKERS_ID);
            ids.add(FRAGMENT_ID);
            for (Person pp : persons) {
                ids.add(pp.id);
            }
            for (long pid : allProfiles()) {
                if (pid != selfId()) ids.add(pid);
            }
            for (long id : ids) {
                final TLRPC.TL_contact c = new TLRPC.TL_contact();
                c.user_id = id;
                r.contacts.add(c);
                r.users.add(userOf(id));
            }
            return r;
        }
        if (req instanceof TLRPC.TL_contacts_resolveUsername) {
            final String un = ((TLRPC.TL_contacts_resolveUsername) req).username;
            Chat uc = chatByUsername(un);
            if (uc == null && un != null) {
                for (Chat g : allChats()) {
                    if (!g.username.isEmpty() && g.username.equalsIgnoreCase(un.replace("@", ""))) uc = g;
                }
            }
            if (uc != null) {
                final TLRPC.TL_contacts_resolvedPeer cr = new TLRPC.TL_contacts_resolvedPeer();
                cr.peer = peerOf(-uc.id);
                cr.chats.add(channelOf(uc));
                addUsers(cr.users, account);
                return cr;
            }
            final TLRPC.User target = findByUsername(un);
            if (target == null) {
                throw new IllegalStateException("ERR:USERNAME_NOT_OCCUPIED");
            }
            final TLRPC.TL_contacts_resolvedPeer r = new TLRPC.TL_contacts_resolvedPeer();
            r.peer = peer(target.id);
            r.users.add(target);
            return r;
        }
        if (req instanceof TLRPC.TL_contacts_search) {
            final String q = ((TLRPC.TL_contacts_search) req).q == null ? "" : ((TLRPC.TL_contacts_search) req).q.toLowerCase().replace("@", "");
            final TLRPC.TL_contacts_found r = new TLRPC.TL_contacts_found();
            for (Chat cc : allChats()) {
                if (!q.isEmpty() && (cc.title + " " + cc.username).toLowerCase().contains(q) && (sees(cc, selfId()) || !cc.username.isEmpty())) {
                    r.my_results.add(peerOf(-cc.id));
                    r.chats.add(channelOf(cc));
                }
            }
            final ArrayList<Long> ids = new ArrayList<>();
            ids.add(BOT_ID);
            ids.add(FATHER_ID);
            ids.add(STICKERS_ID);
            ids.add(FRAGMENT_ID);
            for (Person pp : persons) {
                ids.add(pp.id);
            }
            for (long pid : allProfiles()) {
                if (pid != selfId()) ids.add(pid);
            }
            for (long id : ids) {
                final TLRPC.User u = userOf(id);
                final String hay = ((u.first_name == null ? "" : u.first_name) + " " + (u.last_name == null ? "" : u.last_name) + " " + (u.username == null ? "" : u.username)).toLowerCase();
                if (!q.isEmpty() && hay.contains(q)) {
                    r.my_results.add(peer(id));
                    r.users.add(u);
                }
            }
            return r;
        }
        if (req instanceof TL_stars.getStarGifts) {
            final TL_stars.TL_starGifts r = new TL_stars.TL_starGifts();
            r.hash = now();
            for (Def d : defs) {
                r.gifts.add(starGiftOf(account, d));
            }
            r.users.add(bot());
            r.users.add(self(account));
            return r;
        }
        if (req instanceof TLRPC.TL_payments_getPaymentForm) {
            final TLRPC.InputInvoice inv = ((TLRPC.TL_payments_getPaymentForm) req).invoice;
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftResale) {
                final ArrayList<Found> rl = findAll(((TLRPC.TL_inputInvoiceStarGiftResale) inv).slug, 0, true);
                if (rl.isEmpty()) throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
                final TLRPC.TL_payments_paymentFormStarGift rf = new TLRPC.TL_payments_paymentFormStarGift();
                rf.form_id = 4000000000L + random.nextInt(1000000000);
                rf.invoice = new TLRPC.TL_invoice();
                final MyGift lm = rl.get(0).m;
                final boolean wantTon = lm.resellTon > 0 || ((TLRPC.TL_inputInvoiceStarGiftResale) inv).ton;
                rf.invoice.currency = wantTon ? "TON" : "XTR";
                final TLRPC.TL_labeledPrice rlp = new TLRPC.TL_labeledPrice();
                rlp.label = rl.get(0).d.title;
                rlp.amount = wantTon ? (lm.resellTon > 0 ? lm.resellTon : lm.resell * 5_000_000L) : lm.resell;
                rf.invoice.prices.add(rlp);
                return rf;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
                final TLRPC.TL_payments_paymentFormStarGift tf = new TLRPC.TL_payments_paymentFormStarGift();
                tf.form_id = 4000000000L + random.nextInt(1000000000);
                tf.invoice = new TLRPC.TL_invoice();
                tf.invoice.currency = "XTR";
                final TLRPC.TL_labeledPrice tlp = new TLRPC.TL_labeledPrice();
                tlp.label = "Transfer";
                tlp.amount = 25;
                tf.invoice.prices.add(tlp);
                return tf;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftDropOriginalDetails) {
                final MyGift dm = giftByInput(((TLRPC.TL_inputInvoiceStarGiftDropOriginalDetails) inv).stargift);
                if (dm == null) {
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final TLRPC.TL_payments_paymentFormStarGift df = new TLRPC.TL_payments_paymentFormStarGift();
                df.form_id = 4000000000L + random.nextInt(1000000000);
                df.invoice = new TLRPC.TL_invoice();
                df.invoice.currency = "XTR";
                final TLRPC.TL_labeledPrice dlp = new TLRPC.TL_labeledPrice();
                dlp.label = "Remove description";
                dlp.amount = 200;
                df.invoice.prices.add(dlp);
                return df;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftPrepaidUpgrade) {
                final Rec pr0 = prepaidRec(((TLRPC.TL_inputInvoiceStarGiftPrepaidUpgrade) inv).hash);
                final Def pd = pr0 == null ? null : defById(Long.parseLong(pr0.mname));
                if (pd == null) {
                    log("prepaid FAIL no gift for hash");
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final TLRPC.TL_payments_paymentFormStarGift pf = new TLRPC.TL_payments_paymentFormStarGift();
                pf.form_id = 4000000000L + random.nextInt(1000000000);
                pf.invoice = new TLRPC.TL_invoice();
                pf.invoice.currency = "XTR";
                final TLRPC.TL_labeledPrice plp = new TLRPC.TL_labeledPrice();
                plp.label = pd.title;
                plp.amount = pd.upgrade;
                pf.invoice.prices.add(plp);
                return pf;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftUpgrade) {
                final MyGift um = giftByInput(((TLRPC.TL_inputInvoiceStarGiftUpgrade) inv).stargift);
                final Def ud = um == null ? null : defById(um.def);
                if (ud == null) {
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final TLRPC.TL_payments_paymentFormStarGift uf = new TLRPC.TL_payments_paymentFormStarGift();
                uf.form_id = 4000000000L + random.nextInt(1000000000);
                uf.invoice = new TLRPC.TL_invoice();
                uf.invoice.currency = "XTR";
                final TLRPC.TL_labeledPrice ulp = new TLRPC.TL_labeledPrice();
                ulp.label = ud.title;
                ulp.amount = ud.upgrade;
                uf.invoice.prices.add(ulp);
                return uf;
            }
            if (!(inv instanceof TLRPC.TL_inputInvoiceStarGift)) {
                return null;
            }
            final Def d = defById(((TLRPC.TL_inputInvoiceStarGift) inv).gift_id);
            if (d == null) {
                throw new IllegalStateException("ERR:STARGIFT_INVALID");
            }
            final TLRPC.TL_payments_paymentFormStarGift form = new TLRPC.TL_payments_paymentFormStarGift();
            form.form_id = 4000000000L + random.nextInt(1000000000);
            form.invoice = new TLRPC.TL_invoice();
            form.invoice.currency = "XTR";
            final TLRPC.TL_labeledPrice lp = new TLRPC.TL_labeledPrice();
            lp.label = d.title;
            lp.amount = d.price;
            form.invoice.prices.add(lp);
            return form;
        }
        if (req instanceof TL_stars.TL_payments_sendStarsForm) {
            final TLRPC.InputInvoice inv = ((TL_stars.TL_payments_sendStarsForm) req).invoice;
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftResale) {
                final TLRPC.TL_inputInvoiceStarGiftResale ri = (TLRPC.TL_inputInvoiceStarGiftResale) inv;
                ArrayList<Found> rl = findAll(ri.slug, 0, true);
                if (rl.isEmpty()) {
                    log("resale FAIL no listed gift for slug '" + ri.slug + "'");
                    rl = findAll(ri.slug, 0, false);
                    if (!rl.isEmpty()) {
                        log("resale FAIL gift exists but is not listed (owner " + rl.get(0).owner + ")");
                    }
                    throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
                }
                final Found rf = rl.get(0);
                if (rf.owner == selfId()) {
                    // own listing: just take it off the market (no real buyer in offline mode)
                    final long ownUid = rf.m.uid;
                    for (MyGift x : myGifts) {
                        if (x.uid == ownUid) {
                            x.resell = 0;
                            x.resellTon = 0;
                        }
                    }
                    saveMyGifts();
                    refreshGifts(account);
                    log("resale own listing withdrawn " + ownUid);
                    final TLRPC.TL_payments_paymentResult opr = new TLRPC.TL_payments_paymentResult();
                    opr.updates = new TLRPC.TL_updates();
                    return opr;
                }
                final boolean payTon = rf.m.resellTon > 0 || ri.ton;
                final long price = payTon ? (rf.m.resellTon > 0 ? rf.m.resellTon : rf.m.resell * 5_000_000L) : rf.m.resell;
                final String pk = payTon ? "gram" : "stars";
                final long buyer = ri.to_id == null || isSelfPeer(ri.to_id) ? selfId() : toId(ri.to_id);
                log("resale request slug=" + ri.slug + " owner=" + rf.owner + " buyer=" + buyer + " price=" + price + " " + pk);
                if (buyer == rf.owner) {
                    log("resale FAIL buyer is the owner");
                    throw new IllegalStateException("ERR:STARGIFT_OWNER_INVALID");
                }
                final long bal = prefs().getLong(pk, payTon ? 5000000000L : 100000L);
                if (bal < price) {
                    log("resale FAIL balance " + bal + " < " + price + " (" + pk + ")");
                    throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                }
                final long payer = selfId();
                pendMsg = ri.message == null || ri.message.text == null ? "" : ri.message.text;
                pendHide = !ri.show_name;
                pendFrom = buyer != payer ? payer : 0;
                if (!moveGift(account, rf, buyer, (payTon ? "rT" : "rS") + price, rf.owner, true)) {
                    pendMsg = "";
                    pendHide = false;
                    pendFrom = 0;
                    throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
                }
                final long bal2 = prefs().getLong(pk, payTon ? 5000000000L : 100000L);
                if (payTon) setGram(account, bal2 - price); else setStars(account, bal2 - price);
                tx(account, -price, payTon, "Покупка подарка " + rf.d.title, "", rf.owner);
                final SharedPreferences sp = prefsOf(rf.owner);
                sp.edit().putLong(pk, sp.getLong(pk, payTon ? 5000000000L : 100000L) + price).commit();
                txTo(sp, price, payTon, "Продажа подарка " + rf.d.title, buyer);
                final int sellerAcc = slotOf(rf.owner);
                if (sellerAcc >= 0) walletRefresh(sellerAcc);
                log("resale bought " + rf.m.uid + " by " + buyer + " (payer " + payer + ") from " + rf.owner + " for " + price + (payTon ? " nanoTON" : " stars"));
                final TLRPC.TL_payments_paymentResult rpr = new TLRPC.TL_payments_paymentResult();
                rpr.updates = new TLRPC.TL_updates();
                return rpr;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftTransfer) {
                final TLRPC.TL_inputInvoiceStarGiftTransfer ti = (TLRPC.TL_inputInvoiceStarGiftTransfer) inv;
                final long bal = prefs().getLong("stars", 100000L);
                if (bal < 25) {
                    throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                }
                setStars(account, bal - 25);
                tx(account, -25, false, "Передача подарка", "", toId(ti.to_id));
                transferGift(account, giftByInput(ti.stargift), toId(ti.to_id));
                final TLRPC.TL_payments_paymentResult tpr = new TLRPC.TL_payments_paymentResult();
                tpr.updates = new TLRPC.TL_updates();
                return tpr;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftDropOriginalDetails) {
                final MyGift dm = giftByInput(((TLRPC.TL_inputInvoiceStarGiftDropOriginalDetails) inv).stargift);
                if (dm == null) {
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final long dbal = prefs().getLong("stars", 100000L);
                if (dbal < 200) {
                    throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                }
                setStars(account, dbal - 200);
                tx(account, -200, false, "Удаление описания подарка", "", 0);
                dm.keep = false;
                dm.comment = "";
                saveMyGifts();
                refreshGifts(account);
                log("original details dropped " + dm.uid);
                final TLRPC.TL_payments_paymentResult dpr = new TLRPC.TL_payments_paymentResult();
                dpr.updates = new TLRPC.TL_updates();
                return dpr;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftPrepaidUpgrade) {
                final Rec pr0 = prepaidRec(((TLRPC.TL_inputInvoiceStarGiftPrepaidUpgrade) inv).hash);
                final Def pd = pr0 == null ? null : defById(Long.parseLong(pr0.mname));
                if (pd == null) {
                    log("prepaid FAIL no gift for hash");
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final long puid = pr0.mid;
                final long ppeer = pr0.peer;
                if (prepaidOf(puid) > 0) {
                    throw new IllegalStateException("ERR:STARGIFT_UPGRADE_UNAVAILABLE");
                }
                if (isOtherProfile(ppeer)) {
                    final MyGift rg = asProfile(ppeer, () -> myGiftByUid(puid));
                    if (rg == null || rg.unique) {
                        throw new IllegalStateException("ERR:STARGIFT_UPGRADE_UNAVAILABLE");
                    }
                }
                final long pbal = prefs().getLong("stars", 100000L);
                if (pbal < pd.upgrade) {
                    throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                }
                setStars(account, pbal - pd.upgrade);
                tx(account, -pd.upgrade, false, "Оплата улучшения: " + pd.title, "", ppeer);
                setPrepaid(puid, pd.upgrade);
                log("prepaid upgrade " + puid + " for " + pd.upgrade);
                post(account, () -> pushEdit(account, pr0), 200);
                if (isOtherProfile(ppeer)) {
                    final int pslot = slotOf(ppeer);
                    final long pback = selfId();
                    Utilities.stageQueue.postRunnable(() -> {
                        synchronized (ButterGramOffline.class) {
                            try {
                                enterProfile(ppeer);
                                Rec rr = null;
                                for (Rec x : records) {
                                    if (x.mid == puid && "sgift".equals(x.mkind)) rr = x;
                                }
                                if (rr != null && pslot >= 0) pushEdit(pslot, rr);
                                if (pslot >= 0) refreshGifts(pslot);
                            } catch (Throwable t) {
                                FileLog.e(t);
                            } finally {
                                enter(account);
                            }
                        }
                    }, 400);
                }
                final TLRPC.TL_payments_paymentResult ppr = new TLRPC.TL_payments_paymentResult();
                ppr.updates = new TLRPC.TL_updates();
                return ppr;
            }
            if (inv instanceof TLRPC.TL_inputInvoiceStarGiftUpgrade) {
                final TL_stars.upgradeStarGift uq = new TL_stars.upgradeStarGift();
                uq.keep_original_details = ((TLRPC.TL_inputInvoiceStarGiftUpgrade) inv).keep_original_details;
                uq.stargift = ((TLRPC.TL_inputInvoiceStarGiftUpgrade) inv).stargift;
                final TLObject ur = answer(account, uq);
                final TLRPC.TL_payments_paymentResult upr = new TLRPC.TL_payments_paymentResult();
                upr.updates = ur instanceof TLRPC.Updates ? (TLRPC.Updates) ur : new TLRPC.TL_updates();
                return upr;
            }
            if (!(inv instanceof TLRPC.TL_inputInvoiceStarGift)) {
                return null;
            }
            final TLRPC.TL_inputInvoiceStarGift ig = (TLRPC.TL_inputInvoiceStarGift) inv;
            final Def d = defById(ig.gift_id);
            if (d == null) {
                throw new IllegalStateException("ERR:STARGIFT_INVALID");
            }
            if (d.auc) {
                throw new IllegalStateException("ERR:STARGIFT_INVALID");
            }
            if (!canBuy(d)) {
                throw new IllegalStateException("ERR:STARGIFT_USAGE_LIMITED");
            }
            if (d.prem && !prefs().getBoolean("premium", false)) {
                throw new IllegalStateException("ERR:PREMIUM_ACCOUNT_REQUIRED");
            }
            if (d.supply > 0 && d.sold >= d.supply) {
                throw new IllegalStateException("ERR:STARGIFT_USAGE_LIMITED");
            }
            final long bal = prefs().getLong("stars", 100000L);
            final long cost = d.price + (ig.include_upgrade ? d.upgrade : 0);
            if (bal < cost) {
                throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
            }
            final String cmt = ig.message != null && ig.message.text != null ? ig.message.text : "";
            final long target = isSelfPeer(ig.peer) ? selfId() : toId(ig.peer);
            setStars(account, bal - cost);
            tx(account, -cost, false, d.title, (cmt.isEmpty() ? "" : cmt + " · ") + (ig.hide_name ? "анонимно" : "подарок"), target);
            d.sold++;
            saveDefs();
            if (target == selfId()) {
                final MyGift mg = addMyGift(account, d, false, false, 0, cmt, ig.hide_name);
                if (ig.include_upgrade && d.upgrade > 0) {
                    mg.unique = true;
                    mg.keep = true;
                    d.upgraded++;
                    mg.num = d.upgraded;
                    applyPlan(d, mg);
                    saveDefs();
                    saveMyGifts();
                }
            } else {
                final MyGift mg = new MyGift();
                mg.uid = 6000000000000L + (random.nextLong() & 0xffffffffL);
                mg.def = d.id;
                mg.num = Math.max(1, d.sold);
                mg.comment = cmt;
                mg.hidden = ig.hide_name;
                mg.from = selfId();
                mg.date = now();
                mg.bd = random.nextInt(BACKDROPS.length);
                if (target < 0 && chatById(-target) != null) {
                    mg.chat = target;
                    myGifts.add(mg);
                    saveMyGifts();
                    refreshGifts(account);
                }
                if (ig.include_upgrade && d.upgrade > 0 && target != selfId()) {
                    setPrepaid(mg.uid, d.upgrade);
                }
                giftMessage(account, target, true, mg, d);
                if (isOtherProfile(target)) {
                    crossGift(account, d, mg, target);
                }
            }
            final TLRPC.TL_payments_paymentResult pr = new TLRPC.TL_payments_paymentResult();
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            upd.date = now();
            upd.seq = 0;
            pr.updates = upd;
            return pr;
        }
        if (req instanceof TL_stars.TL_payments_getStarsStatus) {
            return statusOf(account, ((TL_stars.TL_payments_getStarsStatus) req).ton, false);
        }
        if (req instanceof TL_stars.TL_payments_getStarsTransactions) {
            final TL_stars.TL_payments_getStarsTransactions q = (TL_stars.TL_payments_getStarsTransactions) req;
            return statusOf(account, q.ton, true);
        }
        if (req instanceof TL_stars.getStarGiftUpgradeAttributes) {
            final Def d = defById(((TL_stars.getStarGiftUpgradeAttributes) req).gift_id);
            final TL_stars.starGiftUpgradeAttributes r = new TL_stars.starGiftUpgradeAttributes();
            if (d != null) fillAttrs(account, d, r.attributes);
            return r;
        }
        if (req instanceof TL_stars.getStarGiftUpgradePreview) {
            final Def d = defById(((TL_stars.getStarGiftUpgradePreview) req).gift_id);
            final TL_stars.starGiftUpgradePreview p = new TL_stars.starGiftUpgradePreview();
            if (d != null) {
                fillAttrs(account, d, p.sample_attributes);
                final TL_stars.StarGiftUpgradePrice pr = new TL_stars.StarGiftUpgradePrice();
                pr.date = now();
                pr.upgrade_stars = d.upgrade;
                p.prices.add(pr);
            }
            return p;
        }
        if (req instanceof TL_stars.transferStarGift) {
            final TL_stars.transferStarGift tq = (TL_stars.transferStarGift) req;
            transferGift(account, giftByInput(tq.stargift), toId(tq.to_id));
            final TLRPC.TL_updates tu = new TLRPC.TL_updates();
            addUsers(tu.users, account);
            tu.date = now();
            return tu;
        }
        if (req instanceof TL_stars.upgradeStarGift) {
            final MyGift m = giftByInput(((TL_stars.upgradeStarGift) req).stargift);
            if (m == null || m.unique) {
                throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
            }
            final Def d = defById(m.def);
            if (d == null) {
                throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
            }
            final long bal = prefs().getLong("stars", 100000L);
            final long upCost = prepaidOf(m.uid) > 0 ? 0 : d.upgrade;
            if (bal < upCost) {
                throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
            }
            if (upCost > 0) {
                setStars(account, bal - upCost);
                tx(account, -upCost, false, "Улучшение: " + d.title, "#" + m.num, selfId());
            }
            setPrepaid(m.uid, 0);
            Rec orig = null;
            for (Rec x : records) {
                if (x.mid == m.uid && x.mkind.equals("sgift")) orig = x;
            }
            m.unique = true;
            m.pinned = false;
            m.keep = ((TL_stars.upgradeStarGift) req).keep_original_details;
            d.upgraded++;
            if (m.aucNum > 0) {
                m.num = m.aucNum;
                if (d.upgraded < m.num) d.upgraded = m.num;
            } else {
                m.num = d.upgraded;
            }
            applyPlan(d, m);
            saveDefs();
            saveMyGifts();
            if (orig != null && !orig.out && isOtherProfile(orig.peer)) giftEvent(account, d, m, orig.peer, "u", false);
            final Rec r = add(orig == null ? selfId() : orig.peer, true, "");
            r.mkind = "ugift";
            r.mid = m.uid;
            r.mname = String.valueOf(d.id);
            r.mmime = m.comment;
            r.mpath = m.hidden ? "h" : "";
            save();
            final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
            un.message = build(r, false);
            un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
            un.pts_count = 1;
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            upd.updates.add(un);
            addUsers(upd.users, account);
            upd.date = now();
            upd.seq = 0;
            refreshGifts(account);
            return upd;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_bots.setCustomVerification) {
            final org.telegram.tgnet.tl.TL_bots.setCustomVerification q = (org.telegram.tgnet.tl.TL_bots.setCustomVerification) req;
            final long pid = toId(q.peer);
            try {
                final JSONObject m = verMap();
                if (q.enabled) {
                    final JSONObject o = new JSONObject();
                    o.put("icon", verifierIcon());
                    final String d = q.custom_description != null && q.custom_description.text != null ? q.custom_description.text.trim() : "";
                    o.put("desc", d.isEmpty() ? "Verified by Gift Studio" : d);
                    m.put(String.valueOf(pid), o);
                } else {
                    m.remove(String.valueOf(pid));
                }
                world().edit().putString("ver", m.toString()).apply();
            } catch (Exception e) {
                FileLog.e(e);
            }
            log("verification " + (q.enabled ? "set" : "removed") + " for " + pid);
            pushUser(account, pid);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_messages_getSavedReactionTags) {
            return new TLRPC.TL_messages_savedReactionsTagsNotModified();
        }
        if (req instanceof TLRPC.TL_payments_getStarsRevenueStats) {
            throw new IllegalStateException("ERR:CHAT_ADMIN_REQUIRED");
        }
        if (req instanceof TLRPC.TL_messages_getArchivedStickers) {
            final TLRPC.TL_messages_archivedStickers r = new TLRPC.TL_messages_archivedStickers();
            r.count = 0;
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getFeaturedStickers || req instanceof TLRPC.TL_messages_getFeaturedEmojiStickers) {
            return new TLRPC.TL_messages_featuredStickersNotModified();
        }
        if (req instanceof TLRPC.TL_messages_getEmojiStickers) {
            return new TLRPC.TL_messages_allStickersNotModified();
        }
        if (req instanceof TLRPC.TL_messages_getStickerSet) {
            throw new IllegalStateException("ERR:STICKERSET_INVALID");
        }
        if (req instanceof TLRPC.TL_messages_getEmojiKeywords) {
            final TLRPC.TL_emojiKeywordsDifference r = new TLRPC.TL_emojiKeywordsDifference();
            r.lang_code = ((TLRPC.TL_messages_getEmojiKeywords) req).lang_code;
            return r;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_account.getWebBrowserSettings) {
            return new org.telegram.tgnet.tl.TL_account.TL_webBrowserSettings();
        }
        if (req instanceof TLRPC.TL_messages_getCustomEmojiDocuments) {
            final org.telegram.tgnet.Vector<TLRPC.Document> v = new org.telegram.tgnet.Vector<>(TLRPC.Document::TLdeserialize);
            for (Long id : ((TLRPC.TL_messages_getCustomEmojiDocuments) req).document_id) {
                final TLRPC.Document ed = emojiDoc(account, id);
                v.objects.add(ed);
                boolean known = false;
                for (Def kd : defs) {
                    final long kb = patBase(id);
                    if (kd.id == kb || patternId(kd) == kb) known = true;
                    for (Attr ka : kd.attrs) {
                        if ((ka.kind < 2 || ka.kind == 3) && attrDocId(kd, ka) == kb) known = true;
                    }
                }
                log("emojiDoc " + id + (known ? " ok " : " UNKNOWN ") + (ed == null ? "null" : ed.mime_type));
            }
            return v;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_account.updateProfile) {
            final org.telegram.tgnet.tl.TL_account.updateProfile q = (org.telegram.tgnet.tl.TL_account.updateProfile) req;
            final SharedPreferences.Editor ed = prefs().edit();
            if (q.first_name != null) {
                ed.putString("name", q.first_name);
                self(account).first_name = q.first_name;
            }
            if (q.last_name != null) {
                ed.putString("lastname", q.last_name);
                self(account).last_name = q.last_name.isEmpty() ? null : q.last_name;
            }
            if (q.about != null) {
                ed.putString("about", q.about);
            }
            ed.apply();
            applySelf(account);
            return self(account);
        }
        if (req instanceof org.telegram.tgnet.tl.TL_account.updateUsername) {
            final String nu = ((org.telegram.tgnet.tl.TL_account.updateUsername) req).username;
            prefs().edit().putString("username", nu == null ? "" : nu).apply();
            self(account).username = nu == null || nu.isEmpty() ? null : nu;
            applySelf(account);
            return self(account);
        }
        if (req instanceof TLRPC.TL_photos_uploadProfilePhoto) {
            final TLRPC.TL_photos_uploadProfilePhoto q = (TLRPC.TL_photos_uploadProfilePhoto) req;
            final long uid = inputUserId(q.bot);
            if (q.file == null) {
                throw new IllegalStateException("ERR:PHOTO_INVALID");
            }
            final File got = assemble(q.file.id, Math.max(1, q.file.parts), "avatar.jpg");
            if (got == null || !got.exists() || !setAvatar(account, uid, got)) {
                throw new IllegalStateException("ERR:PHOTO_INVALID");
            }
            final TLRPC.TL_photos_photo r = new TLRPC.TL_photos_photo();
            r.photo = avatarPhoto(uid);
            r.users.add(self(account));
            return r;
        }
        if (req instanceof TLRPC.TL_photos_updateProfilePhoto) {
            final TLRPC.TL_photos_photo r = new TLRPC.TL_photos_photo();
            r.photo = avatarPhoto(selfId());
            if (r.photo == null) {
                throw new IllegalStateException("ERR:PHOTO_INVALID");
            }
            r.users.add(self(account));
            return r;
        }
        if (req instanceof TLRPC.TL_photos_getUserPhotos) {
            final long uid = inputUserId(((TLRPC.TL_photos_getUserPhotos) req).user_id);
            final TLRPC.TL_photos_photos r = new TLRPC.TL_photos_photos();
            final TLRPC.TL_photo p = avatarPhoto(uid);
            if (p != null) {
                r.photos.add(p);
            }
            final TLRPC.User u = userOf(uid);
            if (u != null) r.users.add(u);
            return r;
        }
        if (req instanceof TLRPC.TL_photos_deletePhotos) {
            clearAvatar(account, selfId());
            return new org.telegram.tgnet.Vector<TLRPC.Document>(TLRPC.Document::TLdeserialize);
        }
        if (req instanceof TL_stars.saveStarGift) {
            final TL_stars.saveStarGift q = (TL_stars.saveStarGift) req;
            final MyGift mg = giftByInput(q.stargift);
            if (mg != null) {
                mg.unsaved = q.unsave;
                if (q.unsave) mg.pinned = false;
                saveMyGifts();
                refreshGifts(account);
            }
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TL_stars.toggleStarGiftsPinnedToTop) {
            for (MyGift x : myGifts) x.pinned = false;
            int i = 0;
            for (TL_stars.InputSavedStarGift in : ((TL_stars.toggleStarGiftsPinnedToTop) req).stargift) {
                final MyGift mg = giftByInput(in);
                if (mg != null) {
                    mg.pinned = true;
                    mg.pin = i++;
                }
            }
            saveMyGifts();
            refreshGifts(account);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TL_stars.convertStarGift) {
            final MyGift mg = giftByInput(((TL_stars.convertStarGift) req).stargift);
            final Def d = mg == null ? null : defById(mg.def);
            if (mg == null || d == null || mg.unique) {
                throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
            }
            final long gain = Math.max(1, d.price * 8 / 10);
            setStars(account, prefs().getLong("stars", 100000L) + gain);
            tx(account, gain, false, "Продажа подарка", d.title, selfId());
            myGifts.remove(mg);
            saveMyGifts();
            refreshGifts(account);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof org.telegram.tgnet.tl.TL_account.updateEmojiStatus) {
            final TLRPC.EmojiStatus es = ((org.telegram.tgnet.tl.TL_account.updateEmojiStatus) req).emoji_status;
            try {
                final JSONObject o = new JSONObject();
                if (es instanceof TLRPC.TL_emojiStatusCollectible) {
                    final TLRPC.TL_emojiStatusCollectible c = (TLRPC.TL_emojiStatusCollectible) es;
                    o.put("k", "col");
                    o.put("cid", c.collectible_id);
                    o.put("doc", c.document_id);
                    o.put("title", c.title == null ? "" : c.title);
                    o.put("slug", c.slug == null ? "" : c.slug);
                    o.put("pdoc", c.pattern_document_id);
                    o.put("c1", c.center_color);
                    o.put("c2", c.edge_color);
                    o.put("c3", c.pattern_color);
                    o.put("c4", c.text_color);
                    o.put("until", c.until);
                    prefs().edit().putString("emoji_status", o.toString()).apply();
                } else if (es instanceof TLRPC.TL_inputEmojiStatusCollectible) {
                    final long cid = ((TLRPC.TL_inputEmojiStatusCollectible) es).collectible_id;
                    MyGift wm = null;
                    for (MyGift x : myGifts) {
                        if (x.uid == cid) wm = x;
                    }
                    final Def wd = wm == null ? null : defById(wm.def);
                    if (wd == null) throw new IllegalStateException("ERR:COLLECTIBLE_INVALID");
                    final TL_stars.TL_starGiftUnique wg = uniqueOf(account, wd, wm);
                    o.put("k", "col");
                    o.put("cid", cid);
                    o.put("title", wg.title + " #" + wg.num);
                    o.put("slug", wg.slug);
                    o.put("until", ((TLRPC.TL_inputEmojiStatusCollectible) es).until);
                    for (TL_stars.StarGiftAttribute at : wg.attributes) {
                        if (at instanceof TL_stars.starGiftAttributeModel) o.put("doc", ((TL_stars.starGiftAttributeModel) at).document.id);
                        if (at instanceof TL_stars.starGiftAttributePattern) o.put("pdoc", ((TL_stars.starGiftAttributePattern) at).document.id + STATUS_PAT);
                        if (at instanceof TL_stars.starGiftAttributeBackdrop) {
                            final TL_stars.starGiftAttributeBackdrop wb = (TL_stars.starGiftAttributeBackdrop) at;
                            o.put("c1", wb.center_color);
                            o.put("c2", wb.edge_color);
                            o.put("c3", wb.pattern_color);
                            o.put("c4", wb.text_color);
                        }
                    }
                    prefs().edit().putString("emoji_status", o.toString()).apply();
                    log("wear " + o.toString());
                } else if (es instanceof TLRPC.TL_emojiStatus) {
                    o.put("k", "doc");
                    o.put("doc", ((TLRPC.TL_emojiStatus) es).document_id);
                    o.put("until", ((TLRPC.TL_emojiStatus) es).until);
                    prefs().edit().putString("emoji_status", o.toString()).apply();
                } else {
                    prefs().edit().remove("emoji_status").apply();
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            pushUser(account, selfId());
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_help_getAppConfig) {
            final TLRPC.TL_help_appConfig r = new TLRPC.TL_help_appConfig();
            r.hash = 1;
            final TLRPC.TL_jsonObject jo = new TLRPC.TL_jsonObject();
            final TLRPC.TL_jsonObjectValue a = new TLRPC.TL_jsonObjectValue();
            a.key = "stars_purchase_blocked";
            final TLRPC.TL_jsonBool fb = new TLRPC.TL_jsonBool();
            fb.value = false;
            a.value = fb;
            jo.value.add(a);
            final TLRPC.TL_jsonObjectValue b = new TLRPC.TL_jsonObjectValue();
            b.key = "stargifts_blocked";
            b.value = fb;
            jo.value.add(b);
            final TLRPC.TL_jsonObjectValue c = new TLRPC.TL_jsonObjectValue();
            c.key = "stories_posting";
            final TLRPC.TL_jsonString js = new TLRPC.TL_jsonString();
            js.value = "enabled";
            c.value = js;
            jo.value.add(c);
            final TLRPC.TL_jsonObjectValue wv = new TLRPC.TL_jsonObjectValue();
            wv.key = "wallet_available";
            final TLRPC.TL_jsonBool wb = new TLRPC.TL_jsonBool();
            wb.value = true;
            wv.value = wb;
            jo.value.add(wv);
            final TLRPC.TL_jsonObjectValue tu = new TLRPC.TL_jsonObjectValue();
            tu.key = "ton_usd_rate";
            final TLRPC.TL_jsonNumber tn = new TLRPC.TL_jsonNumber();
            tn.value = 0.9;
            tu.value = tn;
            jo.value.add(tu);
            r.config = jo;
            return r;
        }
        if (req instanceof TL_stars.getSavedStarGifts) {
            final TL_stars.TL_payments_savedStarGifts r = new TL_stars.TL_payments_savedStarGifts();
            final long gpid = toId(((TL_stars.getSavedStarGifts) req).peer);
            final boolean gself = isSelfPeer(((TL_stars.getSavedStarGifts) req).peer);
            if (gself || isOtherProfile(gpid) || (gpid < 0 && chatById(-gpid) != null)) {
                final TL_stars.getSavedStarGifts gq = (TL_stars.getSavedStarGifts) req;
                final int gcid = gq.collection_id;
                ArrayList<TL_stars.SavedStarGift> glist;
                if (gpid < 0) {
                    scopeChat = gpid;
                    try {
                        glist = savedGiftsIn(account, gcid);
                    } finally {
                        scopeChat = 0;
                    }
                } else {
                    glist = gself ? savedGiftsIn(account, gcid) : asProfile(gpid, () -> savedGiftsIn(account, gcid));
                }
                glist = new ArrayList<>(glist);
                glist.sort((x1, x2) -> {
                    if (x1.pinned_to_top != x2.pinned_to_top) return x1.pinned_to_top ? -1 : 1;
                    if (x1.date != x2.date) return Integer.compare(x2.date, x1.date);
                    return Long.compare(x2.saved_id, x1.saved_id);
                });
                for (TL_stars.SavedStarGift sg : glist) {
                    if (!gself && sg.unsaved) continue;
                    final boolean uq = sg.gift instanceof TL_stars.TL_starGiftUnique;
                    if (gq.exclude_unsaved && sg.unsaved) continue;
                    if (gq.exclude_saved && !sg.unsaved) continue;
                    if (gq.exclude_unique && uq) continue;
                    if (gq.exclude_upgradable && sg.can_upgrade) continue;
                    if (gq.exclude_unupgradable && !sg.can_upgrade) continue;
                    r.gifts.add(sg);
                }
            }
            r.count = r.gifts.size();
            log("getSavedStarGifts -> " + r.count);
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TLRPC.TL_messages_requestWebView || req instanceof TLRPC.TL_messages_requestSimpleWebView || req instanceof TLRPC.TL_messages_requestMainWebView) {
            TLRPC.InputUser bot = req instanceof TLRPC.TL_messages_requestWebView ? ((TLRPC.TL_messages_requestWebView)req).bot :
                req instanceof TLRPC.TL_messages_requestSimpleWebView ? ((TLRPC.TL_messages_requestSimpleWebView)req).bot : ((TLRPC.TL_messages_requestMainWebView)req).bot;
            if (bot == null || miniApp(bot.user_id) == null) throw failure("BOT_INVALID");
            final TLRPC.TL_webViewResultUrl r = new TLRPC.TL_webViewResultUrl();
            r.query_id = 5000000000L + random.nextInt(1000000);
            r.fullsize = true;
            r.same_origin = true;
            r.url = ButterGramStudio.origin(bot.user_id) + "/";
            return r;
        }
        if (req instanceof TLRPC.TL_messages_prolongWebView) {
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof org.telegram.tgnet.tl.TL_fragment.TL_getCollectibleInfo) {
            final org.telegram.tgnet.tl.TL_fragment.TL_collectibleInfo r = new org.telegram.tgnet.tl.TL_fragment.TL_collectibleInfo();
            final org.telegram.tgnet.tl.TL_fragment.InputCollectible ic = ((org.telegram.tgnet.tl.TL_fragment.TL_getCollectibleInfo) req).collectible;
            String key = "";
            if (ic instanceof org.telegram.tgnet.tl.TL_fragment.TL_inputCollectibleUsername) {
                key = "u:" + ((org.telegram.tgnet.tl.TL_fragment.TL_inputCollectibleUsername) ic).username.toLowerCase();
            } else if (ic instanceof org.telegram.tgnet.tl.TL_fragment.TL_inputCollectiblePhone) {
                key = "p:" + ((org.telegram.tgnet.tl.TL_fragment.TL_inputCollectiblePhone) ic).phone.replaceAll("[^0-9]", "");
            }
            double ton = 250;
            int when = now() - 86400 * 30;
            try {
                final JSONObject vo = new JSONObject(world().getString("coll_vals", "{}")).optJSONObject(key);
                if (vo != null) {
                    ton = vo.optDouble("ton", 250);
                    when = vo.optInt("date", when);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            r.purchase_date = when;
            r.currency = "USD";
            r.amount = Math.round(ton * 5 * 100);
            r.crypto_currency = "TON";
            r.crypto_amount = Math.round(ton * 1e9);
            r.url = "https://fragment.com";
            return r;
        }
        switch (name) {
            case "updateStatus":
            case "setTyping":
            case "registerDevice":
            case "unregisterDevice":
            case "setBotCommands":
            case "reorderPinnedDialogs":
            case "saveDraft":
            case "checkUsername":
            case "saveStarGift":
            case "toggleStarGiftsPinnedToTop":
                return new TLRPC.TL_boolTrue();
        }
        return null;
    }


    // ---------------------------------------------------------------- catalog (gifts, badges)

    private static final class Def {
        long id;
        String title = "";
        int supply;
        int sold;
        long price = 50;
        String issuer = "";
        String glyph = "🎁";
        String file = "";
        long upgrade;
        int attrCounter;
        int upgraded;
        boolean auc;
        int aucStart;
        int aucDur = 300;
        int aucRounds = 3;
        int aucPer = 2;
        long aucMin = 50;
        String wl = "";
        boolean craft;
        int craftPct = 25;
        boolean prem;
        final ArrayList<Attr> attrs = new ArrayList<>();
        /** Planned looks for future upgrades: {number, model, pattern, backdrop} (attribute id + 1, 0 = random). */
        final ArrayList<long[]> plans = new ArrayList<>();
    }

    /** A custom look for upgraded gifts: kind 0 = model, 1 = pattern, 2 = backdrop. */
    private static final class Attr {
        long id;
        int kind;
        String name = "";
        String file = "";
        int center = 0x3b82f6;
        int edge = 0x1e3a8a;
        int pattern = 0x60a5fa;
        int text = 0xffffff;
        int rarity;
    }

    private static final class MyGift {
        long uid;
        long def;
        int num;
        boolean unique;
        boolean pinned;
        int date;
        int bd;
        long from;
        String comment = "";
        boolean hidden;
        boolean unsaved;
        boolean keep;
        int pin;
        long resell;
        long resellTon;
        int aucNum;
        long paid;
        boolean crafted;
        boolean wallet;
        boolean wkeep;
        long craftAttr;
        long chat;
        long aM;
        long aP;
        long aB;
    }

    private static long scopeChat = 0;

    /** Applies (and consumes) the look planned for this upgrade number, if there is one. */
    private static void applyPlan(Def d, MyGift m) {
        for (long[] p : new ArrayList<>(d.plans)) {
            if (p[0] == m.num) {
                m.aM = p[1];
                m.aP = p[2];
                m.aB = p[3];
                d.plans.remove(p);
                saveDefs();
                log("plan applied to " + d.title + " #" + m.num);
            }
        }
    }

    private static Attr attrOfId(Def d, long idPlus1, int kind) {
        if (idPlus1 <= 0) return null;
        for (Attr a : d.attrs) {
            if (a.id == idPlus1 - 1 && (a.kind == kind || (kind == 0 && a.kind == 3))) return a;
        }
        return null;
    }

    private static int chatGiftCount(long chat) {
        int n = 0;
        for (MyGift m : myGifts) {
            if (m.chat == chat && !m.unsaved) n++;
        }
        return n;
    }

    private static int selfGiftCount() {
        return chatGiftCount(0);
    }

    private static long prepaidOf(long uid) {
        final String str = world().getString("pre", "");
        for (String p : str.split(",")) {
            final int i = p.indexOf(':');
            if (i > 0 && p.substring(0, i).equals(String.valueOf(uid))) {
                try {
                    return Long.parseLong(p.substring(i + 1));
                } catch (Exception ignored) {
                }
            }
        }
        return 0;
    }

    private static void setPrepaid(long uid, long amt) {
        final StringBuilder sb = new StringBuilder();
        for (String p : world().getString("pre", "").split(",")) {
            if (p.isEmpty()) continue;
            final int i = p.indexOf(':');
            if (i > 0 && p.substring(0, i).equals(String.valueOf(uid))) continue;
            sb.append(p).append(',');
        }
        if (amt > 0) sb.append(uid).append(':').append(amt).append(',');
        world().edit().putString("pre", sb.toString()).apply();
    }

    private static final class Badge {
        long id;
        String title = "";
        String desc = "";
        String glyph = "✅";
        String file = "";
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Def> defs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.CopyOnWriteArrayList<MyGift> myGifts = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.CopyOnWriteArrayList<Badge> badges = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static final int[][] BACKDROPS = {
            {0xE8B16B, 0xB5702E, 0xFFE2B0},
            {0xFF6B81, 0xB3203A, 0xFFC2CC},
            {0x6EC1FF, 0x2A6FB8, 0xCDEBFF},
            {0x56E0D2, 0x138A86, 0xC6FFF8},
            {0x8DDB6E, 0x3C8A28, 0xE0FFD0},
            {0xFFD45E, 0xB38612, 0xFFF1BF},
            {0xB59CFF, 0x5A3FB8, 0xE6DCFF},
            {0xFFA8D5, 0xC4488F, 0xFFE0F1},
    };

    private static final String[][] SEED = {
            {"bear", "🧸", "Plush Bear", "25"},
            {"rose", "🌹", "Red Rose", "25"},
            {"cake", "🎂", "Sweet Cake", "50"},
            {"rocket", "🚀", "Rocket", "50"},
            {"diamond", "💎", "Diamond", "100"},
            {"frog", "🐸", "Pepe", "100"},
            {"crown", "👑", "Crown", "100"},
            {"ghost", "👻", "Ghost", "50"},
    };

    private static File dir() {
        final File d = new File(ApplicationLoader.applicationContext.getFilesDir(), "offline");
        d.mkdirs();
        return d;
    }

    private static String copyAsset(String name) {
        try {
            final File f = new File(dir(), "gift_" + name);
            if (!f.exists() || f.length() == 0) {
                try (java.io.InputStream in = ApplicationLoader.applicationContext.getAssets().open("gifts/" + name);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                    final byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            return f.getAbsolutePath();
        } catch (Exception e) {
            FileLog.e(e);
            return "";
        }
    }

    private static boolean hasDef(long id) {
        for (Def d : defs) if (d.id == id) return true;
        return false;
    }

    private static void addDefaultGifts() {
        if (!hasDef(7100000100L)) {
            final Def m = new Def();
            m.id = 7100000100L;
            m.title = "Monkey";
            m.glyph = "🐵";
            m.price = 100;
            m.upgrade = 300;
            m.file = copyAsset("monkey.tgs");
            final String[] nm = {"Hear-no-evil", "See-no-evil", "Speak-no-evil"};
            final String[] fl = {"hear.tgs", "see.tgs", "speak.tgs"};
            final int[] rr = {150, 350, 500};
            for (int i = 0; i < 3; i++) {
                final Attr a = new Attr();
                a.id = i + 1;
                a.kind = 0;
                a.name = nm[i];
                a.file = copyAsset(fl[i]);
                a.rarity = rr[i];
                m.attrs.add(a);
            }
            m.attrCounter = 3;
            defs.add(m);
        }
        if (!hasDef(7100000101L)) {
            final Def l = new Def();
            l.id = 7100000101L;
            l.title = "Lollipop";
            l.glyph = "🍭";
            l.price = 50;
            l.file = copyAsset("lollipop.tgs");
            defs.add(l);
        }
    }

    private static void loadCatalog() {
        try {
            final String ds = world().getString("defs", null);
            if (ds == null) {
                world().edit().putBoolean("seed_mig41", true).apply();
                addDefaultGifts();
                saveDefs();
            } else {
                final JSONArray arr = new JSONArray(ds);
                for (int i = 0; i < arr.length(); i++) {
                    final JSONObject o = arr.getJSONObject(i);
                    final Def d = new Def();
                    d.id = o.getLong("id");
                    d.title = o.getString("title");
                    d.supply = o.getInt("supply");
                    d.sold = o.getInt("sold");
                    d.price = o.getLong("price");
                    d.issuer = o.optString("issuer", "");
                    d.glyph = o.optString("glyph", "🎁");
                    d.file = o.optString("file", "");
                    d.upgrade = o.optLong("upgrade", 0);
                    d.attrCounter = o.optInt("attrc", 0);
                    d.upgraded = o.optInt("upgraded", 0);
                    d.auc = o.optBoolean("auc", false);
                    d.aucStart = o.optInt("aucs", 0);
                    d.aucDur = o.optInt("aucd", 300);
                    d.aucRounds = o.optInt("aucr", 3);
                    d.aucPer = o.optInt("aucp", 2);
                    d.aucMin = o.optLong("aucm", 50);
                    d.wl = o.optString("wl", "");
                    d.prem = o.optBoolean("prem", false);
                    d.craft = o.optBoolean("craft", false);
                    d.craftPct = o.optInt("craftp", 25);
                    final JSONArray pl = o.optJSONArray("plans");
                    if (pl != null) {
                        for (int k = 0; k < pl.length(); k++) {
                            final JSONObject po = pl.getJSONObject(k);
                            d.plans.add(new long[]{po.optLong("n"), po.optLong("m"), po.optLong("p"), po.optLong("b")});
                        }
                    }
                    final JSONArray aa = o.optJSONArray("attrs");
                    if (aa != null) {
                        for (int k = 0; k < aa.length(); k++) {
                            final JSONObject ao = aa.getJSONObject(k);
                            final Attr at = new Attr();
                            at.id = ao.getLong("id");
                            at.kind = ao.getInt("kind");
                            at.name = ao.optString("name", "");
                            at.file = ao.optString("file", "");
                            at.center = ao.optInt("center", at.center);
                            at.edge = ao.optInt("edge", at.edge);
                            at.pattern = ao.optInt("pattern", at.pattern);
                            at.text = ao.optInt("text", at.text);
                            at.rarity = ao.optInt("rarity", 0);
                            d.attrs.add(at);
                        }
                    }
                    defs.add(d);
                }
            }
            if (ds != null && !world().getBoolean("seed_mig41", false)) {
                // v41: drop the old built-in gifts (only ones nobody owns) and add Monkey + Lollipop
                for (int i = defs.size() - 1; i >= 0; i--) {
                    final Def od = defs.get(i);
                    if (od.id >= 7100000000L && od.id < 7100000008L && od.sold == 0) defs.remove(i);
                }
                addDefaultGifts();
                saveDefs();
                world().edit().putBoolean("seed_mig41", true).apply();
            }
            final JSONArray ba = new JSONArray(world().getString("badges", "[]"));
            for (int i = 0; i < ba.length(); i++) {
                final JSONObject o = ba.getJSONObject(i);
                final Badge b = new Badge();
                b.id = o.getLong("id");
                b.title = o.getString("title");
                b.desc = o.optString("desc", "");
                b.glyph = o.optString("glyph", "✅");
                b.file = o.optString("file", "");
                badges.add(b);
            }
            if (!world().getBoolean("badge_mig3", false)) {
                // documents cached by older builds have no thumbs, so give static badges a fresh id once
                for (Badge b : badges) {
                    if (b.file != null && b.file.toLowerCase().endsWith(".tgs")) continue;
                    final long oldId = b.id;
                    b.id = 7300000000L + world().getInt("badge_counter", 0);
                    world().edit().putInt("badge_counter", world().getInt("badge_counter", 0) + 1).apply();
                    for (long pid : allProfiles()) {
                        if (prefsOf(pid).getLong("badge", 0) == oldId) prefsOf(pid).edit().putLong("badge", b.id).apply();
                    }
                }
                final JSONArray nb = new JSONArray();
                for (Badge b : badges) {
                    final JSONObject o = new JSONObject();
                    o.put("id", b.id);
                    o.put("title", b.title);
                    o.put("desc", b.desc);
                    o.put("glyph", b.glyph);
                    o.put("file", b.file);
                    nb.put(o);
                }
                world().edit().putString("badges", nb.toString()).putBoolean("badge_mig3", true).apply();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void loadMyGifts() {
        try {
            final JSONArray ma = new JSONArray(prefs().getString("mygifts", "[]"));
            for (int i = 0; i < ma.length(); i++) {
                final JSONObject o = ma.getJSONObject(i);
                final MyGift m = new MyGift();
                m.uid = o.getLong("uid");
                m.def = o.getLong("def");
                m.num = o.getInt("num");
                m.unique = o.getBoolean("unique");
                m.pinned = o.getBoolean("pinned");
                m.date = o.getInt("date");
                m.bd = o.getInt("bd");
                m.from = o.optLong("from", 0);
                m.comment = o.optString("comment", "");
                m.hidden = o.optBoolean("hidden", false);
                m.unsaved = o.optBoolean("unsaved", false);
                m.keep = o.optBoolean("keep", false);
                m.pin = o.optInt("pin", 0);
                m.resell = o.optLong("resell", 0);
                m.resellTon = o.optLong("resellTon", 0);
                m.aucNum = o.optInt("aucNum", 0);
                m.crafted = o.optBoolean("crafted", false);
                m.wallet = o.optBoolean("wallet", false);
                m.wkeep = o.optBoolean("wkeep", false);
                m.craftAttr = o.optLong("craftAttr", 0);
                m.paid = o.optLong("paid", 0);
                m.chat = o.optLong("chat", 0);
                m.aM = o.optLong("aM", 0);
                m.aP = o.optLong("aP", 0);
                m.aB = o.optLong("aB", 0);
                myGifts.add(m);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void saveDefs() {
        try {
            final JSONArray arr = new JSONArray();
            for (Def d : defs) {
                final JSONObject o = new JSONObject();
                o.put("id", d.id);
                o.put("title", d.title);
                o.put("supply", d.supply);
                o.put("sold", d.sold);
                o.put("price", d.price);
                o.put("issuer", d.issuer);
                o.put("glyph", d.glyph);
                o.put("file", d.file);
                o.put("upgrade", d.upgrade);
                o.put("attrc", d.attrCounter);
                o.put("upgraded", d.upgraded);
                o.put("auc", d.auc);
                o.put("aucs", d.aucStart);
                o.put("aucd", d.aucDur);
                o.put("aucr", d.aucRounds);
                o.put("aucp", d.aucPer);
                o.put("aucm", d.aucMin);
                o.put("wl", d.wl);
                o.put("prem", d.prem);
                o.put("craft", d.craft);
                o.put("craftp", d.craftPct);
                final JSONArray pl = new JSONArray();
                for (long[] p : d.plans) {
                    final JSONObject po = new JSONObject();
                    po.put("n", p[0]);
                    po.put("m", p[1]);
                    po.put("p", p[2]);
                    po.put("b", p[3]);
                    pl.put(po);
                }
                o.put("plans", pl);
                final JSONArray aa = new JSONArray();
                for (Attr at : d.attrs) {
                    final JSONObject ao = new JSONObject();
                    ao.put("id", at.id);
                    ao.put("kind", at.kind);
                    ao.put("name", at.name);
                    ao.put("file", at.file);
                    ao.put("center", at.center);
                    ao.put("edge", at.edge);
                    ao.put("pattern", at.pattern);
                    ao.put("text", at.text);
                    ao.put("rarity", at.rarity);
                    aa.put(ao);
                }
                o.put("attrs", aa);
                arr.put(o);
            }
            world().edit().putString("defs", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static JSONObject giftJson(MyGift m) throws Exception {
        final JSONObject o = new JSONObject();
        o.put("uid", m.uid);
                o.put("def", m.def);
                o.put("num", m.num);
                o.put("unique", m.unique);
                o.put("pinned", m.pinned);
                o.put("date", m.date);
                o.put("bd", m.bd);
                o.put("from", m.from);
                o.put("comment", m.comment);
                o.put("hidden", m.hidden);
                o.put("unsaved", m.unsaved);
                o.put("keep", m.keep);
                o.put("pin", m.pin);
                o.put("resell", m.resell);
                o.put("resellTon", m.resellTon);
                o.put("aucNum", m.aucNum);
                o.put("crafted", m.crafted);
                o.put("wallet", m.wallet);
                o.put("wkeep", m.wkeep);
                o.put("craftAttr", m.craftAttr);
                o.put("paid", m.paid);
                o.put("chat", m.chat);
                o.put("aM", m.aM);
                o.put("aP", m.aP);
                o.put("aB", m.aB);
        return o;
    }

    /** Moves a gift between two profiles by editing their saved lists directly (no profile switching). */
    private static boolean moveRaw(long owner, long buyer, long uid, MyGift c) {
        synchronized (ButterGramOffline.class) {
            try {
                final SharedPreferences os = prefsOf(owner);
                final JSONArray src = new JSONArray(os.getString("mygifts", "[]"));
                final JSONArray left = new JSONArray();
                boolean found = false;
                for (int k = 0; k < src.length(); k++) {
                    final JSONObject x = src.getJSONObject(k);
                    if (x.optLong("uid") == uid) {
                        found = true;
                    } else {
                        left.put(x);
                    }
                }
                if (!found) {
                    log("move FAIL gift " + uid + " not in owner " + owner);
                    return false;
                }
                os.edit().putString("mygifts", left.toString()).commit();
                final SharedPreferences bs = prefsOf(buyer);
                final JSONArray dst = owner == buyer ? left : new JSONArray(bs.getString("mygifts", "[]"));
                dst.put(giftJson(c));
                bs.edit().putString("mygifts", dst.toString()).commit();
                final long back = activeId;
                activeId = -1;
                enterProfile(back);
                return true;
            } catch (Exception e) {
                FileLog.e(e);
                log("move FAIL " + e);
                return false;
            }
        }
    }

    private static void saveMyGifts() {
        try {
            final JSONArray arr = new JSONArray();
            for (MyGift m : myGifts) {
                final JSONObject o = new JSONObject();
                o.put("uid", m.uid);
                o.put("def", m.def);
                o.put("num", m.num);
                o.put("unique", m.unique);
                o.put("pinned", m.pinned);
                o.put("date", m.date);
                o.put("bd", m.bd);
                o.put("from", m.from);
                o.put("comment", m.comment);
                o.put("hidden", m.hidden);
                o.put("unsaved", m.unsaved);
                o.put("keep", m.keep);
                o.put("pin", m.pin);
                o.put("resell", m.resell);
                o.put("resellTon", m.resellTon);
                o.put("aucNum", m.aucNum);
                o.put("crafted", m.crafted);
                o.put("wallet", m.wallet);
                o.put("wkeep", m.wkeep);
                o.put("craftAttr", m.craftAttr);
                o.put("paid", m.paid);
                o.put("chat", m.chat);
                o.put("aM", m.aM);
                o.put("aP", m.aP);
                o.put("aB", m.aB);
                arr.put(o);
            }
            prefs().edit().putString("mygifts", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void saveBadges() {
        try {
            final JSONArray arr = new JSONArray();
            for (Badge b : badges) {
                final JSONObject o = new JSONObject();
                o.put("id", b.id);
                o.put("title", b.title);
                o.put("desc", b.desc);
                o.put("glyph", b.glyph);
                o.put("file", b.file);
                arr.put(o);
            }
            world().edit().putString("badges", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // ---------------------------------------------------------------- gift collections

    private static JSONArray collsLoad() {
        try {
            return new JSONArray(prefs().getString("colls", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void collsSave(JSONArray a) {
        prefs().edit().putString("colls", a.toString()).apply();
    }

    private static JSONObject collFind(JSONArray a, int id) {
        for (int i = 0; i < a.length(); i++) {
            final JSONObject o = a.optJSONObject(i);
            if (o != null && o.optInt("id") == id) return o;
        }
        return null;
    }

    private static ArrayList<Long> collGifts(JSONObject o) {
        final ArrayList<Long> out = new ArrayList<>();
        final JSONArray g = o.optJSONArray("g");
        if (g == null) return out;
        for (int i = 0; i < g.length(); i++) {
            final long uid = g.optLong(i);
            if (myGiftByUid(uid) != null && !out.contains(uid)) out.add(uid);
        }
        return out;
    }

    private static void collPut(JSONObject o, ArrayList<Long> uids) {
        try {
            final JSONArray g = new JSONArray();
            for (long u : uids) g.put(u);
            o.put("g", g);
            o.put("h", (o.optString("t").hashCode() * 31L + uids.hashCode() + now()) & 0x7fffffffffffL);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static TL_stars.TL_starGiftCollection collOf(int account, JSONObject o) {
        final TL_stars.TL_starGiftCollection c = new TL_stars.TL_starGiftCollection();
        c.collection_id = o.optInt("id");
        c.title = o.optString("t", "");
        final ArrayList<Long> g = collGifts(o);
        c.gifts_count = g.size();
        c.hash = o.optLong("h", 1);
        if (!g.isEmpty()) {
            final MyGift m = myGiftByUid(g.get(0));
            final Def d = m == null ? null : defById(m.def);
            if (d != null) {
                c.icon = makeDoc(account, d.id, d.glyph, false, d.file);
                c.flags |= 1;
            }
        }
        return c;
    }

    private static TL_stars.TL_starGiftCollections collsList(int account) {
        final TL_stars.TL_starGiftCollections r = new TL_stars.TL_starGiftCollections();
        final JSONArray a = collsLoad();
        for (int i = 0; i < a.length(); i++) {
            final JSONObject o = a.optJSONObject(i);
            if (o != null) r.collections.add(collOf(account, o));
        }
        return r;
    }

    private static ArrayList<TL_stars.SavedStarGift> savedGiftsIn(int account, int cid) {
        final ArrayList<TL_stars.SavedStarGift> all = savedGifts(account);
        if (cid == 0) return all;
        final JSONObject o = collFind(collsLoad(), cid);
        final ArrayList<TL_stars.SavedStarGift> out = new ArrayList<>();
        if (o == null) return out;
        for (long uid : collGifts(o)) {
            for (TL_stars.SavedStarGift sg : all) {
                if (sg.saved_id == uid) out.add(sg);
            }
        }
        return out;
    }

    private static ArrayList<Long> uidsOf(ArrayList<TL_stars.InputSavedStarGift> in) {
        final ArrayList<Long> out = new ArrayList<>();
        for (TL_stars.InputSavedStarGift x : in) {
            final MyGift m = giftByInput(x);
            if (m != null && !out.contains(m.uid)) out.add(m.uid);
        }
        return out;
    }

    private static TLObject answerCollections(int account, TLObject req) {
        try {
            if (req instanceof TL_stars.getStarGiftCollections) {
                final TLRPC.InputPeer pe = ((TL_stars.getStarGiftCollections) req).peer;
                if (isSelfPeer(pe)) return collsList(account);
                final long pid = toId(pe);
                if (isOtherProfile(pid)) return asProfile(pid, () -> collsList(account));
                return new TL_stars.TL_starGiftCollections();
            }
            if (req instanceof TL_stars.createStarGiftCollection) {
                final TL_stars.createStarGiftCollection q = (TL_stars.createStarGiftCollection) req;
                final JSONArray a = collsLoad();
                final int id = prefs().getInt("colls_n", 0) + 1;
                prefs().edit().putInt("colls_n", id).apply();
                final JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("t", q.title == null ? "" : q.title);
                collPut(o, uidsOf(q.stargift));
                a.put(o);
                collsSave(a);
                return collOf(account, o);
            }
            if (req instanceof TL_stars.updateStarGiftCollection) {
                final TL_stars.updateStarGiftCollection q = (TL_stars.updateStarGiftCollection) req;
                final JSONArray a = collsLoad();
                final JSONObject o = collFind(a, q.collection_id);
                if (o == null) throw new IllegalStateException("ERR:COLLECTION_ID_INVALID");
                ArrayList<Long> g = collGifts(o);
                if ((q.flags & 1) != 0) o.put("t", q.title == null ? "" : q.title);
                if ((q.flags & 2) != 0) g.removeAll(uidsOf(q.delete_stargift));
                if ((q.flags & 4) != 0) {
                    final ArrayList<Long> add = uidsOf(q.add_stargift);
                    g.removeAll(add);
                    g.addAll(0, add);
                }
                if ((q.flags & 8) != 0) {
                    final ArrayList<Long> ord = uidsOf(q.order);
                    for (long u : g) {
                        if (!ord.contains(u)) ord.add(u);
                    }
                    g = ord;
                }
                collPut(o, g);
                collsSave(a);
                return collOf(account, o);
            }
            if (req instanceof TL_stars.deleteStarGiftCollection) {
                final JSONArray a = collsLoad();
                final JSONArray n = new JSONArray();
                final int id = ((TL_stars.deleteStarGiftCollection) req).collection_id;
                for (int i = 0; i < a.length(); i++) {
                    if (a.optJSONObject(i).optInt("id") != id) n.put(a.get(i));
                }
                collsSave(n);
                return new TLRPC.TL_boolTrue();
            }
            if (req instanceof TL_stars.reorderStarGiftCollections) {
                final JSONArray a = collsLoad();
                final JSONArray n = new JSONArray();
                for (int id : ((TL_stars.reorderStarGiftCollections) req).order) {
                    final JSONObject o = collFind(a, id);
                    if (o != null) n.put(o);
                }
                for (int i = 0; i < a.length(); i++) {
                    if (collFind(n, a.getJSONObject(i).optInt("id")) == null) n.put(a.get(i));
                }
                collsSave(n);
                return new TLRPC.TL_boolTrue();
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    private static ArrayList<Integer> collIdsOf(long uid) {
        final ArrayList<Integer> out = new ArrayList<>();
        final JSONArray a = collsLoad();
        for (int i = 0; i < a.length(); i++) {
            final JSONObject o = a.optJSONObject(i);
            if (o != null && collGifts(o).contains(uid)) out.add(o.optInt("id"));
        }
        return out;
    }

    // ---------------------------------------------------------------- gift events and offers

    private static MyGift synthGift(Def d, long uid, int num, int bd) {
        final MyGift g = new MyGift();
        g.uid = uid;
        g.def = d.id;
        g.num = Math.max(1, num);
        g.bd = bd;
        g.unique = true;
        g.date = now();
        return g;
    }

    private static void tfill(Rec r, Def d, MyGift m, String type) {
        r.mkind = "tgift";
        r.mid = m.uid;
        r.mname = String.valueOf(d.id);
        r.mw = m.num;
        r.mh = m.bd;
        r.mpath = type;
        r.mmime = String.valueOf(m.craftAttr);
    }

    /** Service messages for a transfer / resale / accepted offer ("t", "rS12", "rT345", "oS12") or an upgrade notice ("u"). */
    private static void giftEvent(int account, Def d, MyGift m, long other, String type, boolean mine) {
        final long me = selfId();
        if (mine) {
            final Rec r = add(other, true, "");
            tfill(r, d, m, type);
            save();
            post(account, () -> deliver(account, r, false), 300);
        }
        if (isOtherProfile(other)) {
            Utilities.stageQueue.postRunnable(() -> {
                synchronized (ButterGramOffline.class) {
                    try {
                        enterProfile(other);
                        final Rec q = add(me, false, "");
                        tfill(q, d, m, type);
                        save();
                        final int slot = slotOf(other);
                        if (slot >= 0) deliver(slot, q, true);
                    } catch (Throwable t) {
                        FileLog.e(t);
                    } finally {
                        enter(account);
                    }
                }
            }, 400);
        }
    }

    private static TLRPC.Message buildTgift(Rec r, boolean unread) {
        final Def d = defById(Long.parseLong(r.mname));
        if (d == null) return null;
        final MyGift mg = synthGift(d, r.mid, r.mw, r.mh);
        final char t = r.mpath.isEmpty() ? 't' : r.mpath.charAt(0);
        mg.crafted = t == 'c';
        try {
            mg.craftAttr = Long.parseLong(r.mmime);
        } catch (Exception ignored) {
        }
        final TL_stars.TL_starGiftUnique g = uniqueOf(acc(), d, mg);
        final long owner;
        if (t == 't') owner = r.out ? r.peer : selfId();
        else if (t == 'r') owner = r.out ? selfId() : r.peer;
        else if (t == 'o') owner = r.out ? r.peer : selfId();
        else owner = r.peer;
        g.owner_id = peer(owner);
        g.flags |= 1;
        final TLRPC.TL_messageActionStarGiftUnique a = new TLRPC.TL_messageActionStarGiftUnique();
        a.gift = g;
        a.saved = true;
        a.saved_id = r.mid;
        if (t == 'c') {
            a.craft = true;
            a.from_id = peer(selfId());
        } else if (t == 'u') {
            a.upgrade = true;
            a.from_id = peer(selfId());
        } else {
            a.from_id = peer(r.peer);
            if (t == 't') {
                a.transferred = true;
            } else {
                final long amt;
                try {
                    amt = Long.parseLong(r.mpath.substring(2));
                } catch (Exception e) {
                    return null;
                }
                if (r.mpath.charAt(1) == 'T') {
                    final TL_stars.TL_starsTonAmount ta = new TL_stars.TL_starsTonAmount();
                    ta.amount = amt;
                    a.resale_amount = ta;
                } else {
                    a.resale_amount = TL_stars.StarsAmount.ofStars(amt);
                }
                a.from_offer = t == 'o';
            }
        }
        final TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = r.id;
        m.date = r.date;
        m.out = r.out;
        m.unread = unread;
        m.flags = 256 | (r.out ? 2 : 0);
        m.from_id = peer(r.out ? selfId() : r.peer);
        m.peer_id = peer(r.peer);
        m.dialog_id = r.peer;
        m.action = a;
        return m;
    }

    private static JSONArray offersLoad() {
        try {
            return new JSONArray(world().getString("offers", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void offersSave(JSONArray a) {
        world().edit().putString("offers", a.toString()).apply();
    }

    private static JSONObject offerById(JSONArray a, long id) {
        for (int i = 0; i < a.length(); i++) {
            final JSONObject o = a.optJSONObject(i);
            if (o != null && o.optLong("id") == id) return o;
        }
        return null;
    }

    private static TLRPC.Message buildOffer(Rec r, boolean unread) {
        final JSONObject o = offerById(offersLoad(), r.mid);
        final Def d = defById(Long.parseLong(r.mname));
        if (o == null || d == null) return null;
        final String st = o.optString("st", "p");
        final MyGift mg = synthGift(d, o.optLong("uid"), r.mw, r.mh);
        final TL_stars.TL_starGiftUnique g = uniqueOf(acc(), d, mg);
        g.owner_id = peer("a".equals(st) ? o.optLong("buyer") : o.optLong("owner"));
        g.flags |= 1;
        final TLRPC.TL_messageActionStarGiftPurchaseOffer a = new TLRPC.TL_messageActionStarGiftPurchaseOffer();
        a.gift = g;
        a.accepted = "a".equals(st);
        a.declined = "d".equals(st);
        a.expires_at = o.optInt("exp");
        if (o.optBoolean("ton")) {
            final TL_stars.TL_starsTonAmount ta = new TL_stars.TL_starsTonAmount();
            ta.amount = o.optLong("price");
            a.price = ta;
        } else {
            a.price = TL_stars.StarsAmount.ofStars(o.optLong("price"));
        }
        final TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = r.id;
        m.date = r.date;
        m.out = r.out;
        m.unread = unread;
        m.flags = 256 | (r.out ? 2 : 0);
        m.from_id = peer(r.out ? selfId() : r.peer);
        m.peer_id = peer(r.peer);
        m.dialog_id = r.peer;
        m.action = a;
        return m;
    }

    private static void pushEdit(int account, Rec r) {
        enter(account);
        final TL_update.TL_updateEditMessage ue = new TL_update.TL_updateEditMessage();
        ue.message = build(r, false);
        ue.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
        ue.pts_count = 1;
        final TLRPC.TL_updates upd = new TLRPC.TL_updates();
        upd.updates.add(ue);
        addUsers(upd.users, account);
        upd.date = now();
        upd.seq = 0;
        MessagesController.getInstance(account).processUpdates(upd, false);
    }

    private static void offerRefresh(int account, JSONObject o) {
        final long id = o.optLong("id");
        for (long pid : new long[]{o.optLong("buyer"), o.optLong("owner")}) {
            if (pid == selfId()) {
                post(account, () -> {
                    for (Rec x : records) {
                        if ("offer".equals(x.mkind) && x.mid == id) pushEdit(account, x);
                    }
                }, 200);
            } else if (isOtherProfile(pid)) {
                Utilities.stageQueue.postRunnable(() -> {
                    synchronized (ButterGramOffline.class) {
                        try {
                            enterProfile(pid);
                            final int slot = slotOf(pid);
                            if (slot >= 0) {
                                for (Rec x : records) {
                                    if ("offer".equals(x.mkind) && x.mid == id) pushEdit(slot, x);
                                }
                            }
                        } catch (Throwable t) {
                            FileLog.e(t);
                        } finally {
                            enter(account);
                        }
                    }
                }, 300);
            }
        }
    }

    private static void offerRefund(JSONObject o) {
        final boolean ton = o.optBoolean("ton");
        final long amt = o.optLong("price");
        final String pk = ton ? "gram" : "stars";
        asProfile(o.optLong("buyer"), () -> {
            prefs().edit().putLong(pk, prefs().getLong(pk, ton ? 5000000000L : 100000L) + amt).apply();
            tx(acc(), amt, ton, "Возврат оффера", "", o.optLong("owner"));
            return 0;
        });
    }

    private static long offersLastTick;

    private static void offersTick(int account) {
        final long t = System.currentTimeMillis();
        if (t - offersLastTick < 1500) return;
        offersLastTick = t;
        final JSONArray a = offersLoad();
        boolean changed = false;
        for (int i = 0; i < a.length(); i++) {
            final JSONObject o = a.optJSONObject(i);
            if (o == null || !"p".equals(o.optString("st", "p")) || o.optInt("exp") > now()) continue;
            try {
                o.put("st", "x");
                offerRefund(o);
                changed = true;
                offerRefresh(account, o);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        if (changed) offersSave(a);
    }

    /** Picks a craft-only model; higher tiers become likelier with more ingredients. */
    private static long pickCraftModel(Def d, int ingredients) {
        final int[] w = {0, 50, 30, 15, 5};
        final ArrayList<Attr> l = new ArrayList<>();
        int total = 0;
        for (Attr a : d.attrs) {
            if (a.kind != 3) continue;
            final int t = Math.max(1, Math.min(4, a.rarity));
            final int ww = w[t] + (t - 1) * (ingredients - 2) * 4;
            l.add(a);
            total += ww;
        }
        if (l.isEmpty()) return 0;
        int roll = random.nextInt(Math.max(1, total));
        for (Attr a : l) {
            final int t = Math.max(1, Math.min(4, a.rarity));
            roll -= w[t] + (t - 1) * (ingredients - 2) * 4;
            if (roll < 0) return a.id;
        }
        return l.get(0).id;
    }

    private static TLObject answerOffers(int account, TLObject req) {
        try {
            if (req instanceof TL_stars.getCraftStarGifts) {
                final long gid = ((TL_stars.getCraftStarGifts) req).gift_id;
                final TL_stars.TL_payments_savedStarGifts r = new TL_stars.TL_payments_savedStarGifts();
                for (TL_stars.SavedStarGift sg : savedGifts(account)) {
                    if (sg.gift instanceof TL_stars.TL_starGiftUnique && ((TL_stars.TL_starGiftUnique) sg.gift).gift_id == gid
                        && !((TL_stars.TL_starGiftUnique) sg.gift).crafted) r.gifts.add(sg);
                }
                r.count = r.gifts.size();
                addUsers(r.users, account);
                return r;
            }
            if (req instanceof TL_stars.craftStarGift) {
                final TL_stars.craftStarGift q = (TL_stars.craftStarGift) req;
                final ArrayList<MyGift> src = new ArrayList<>();
                for (TL_stars.InputSavedStarGift x : q.stargift) {
                    final MyGift m = giftByInput(x);
                    if (m == null || !m.unique || m.crafted || src.contains(m)) throw new IllegalStateException("ERR:STARGIFT_CRAFT_UNAVAILABLE");
                    if (!src.isEmpty() && m.def != src.get(0).def) throw new IllegalStateException("ERR:STARGIFT_CRAFT_UNAVAILABLE");
                    src.add(m);
                }
                if (src.size() < 1 || src.size() > 4) throw new IllegalStateException("ERR:STARGIFT_CRAFT_UNAVAILABLE");
                final Def d = defById(src.get(0).def);
                if (d == null || !d.craft) throw new IllegalStateException("ERR:STARGIFT_CRAFT_UNAVAILABLE");
                final int chance = Math.min(900, d.craftPct * 10 * src.size());
                final boolean win = random.nextInt(1000) < chance;
                final int bd = src.get(random.nextInt(src.size())).bd;
                myGifts.removeAll(src);
                final TLRPC.TL_updates upd = new TLRPC.TL_updates();
                upd.date = now();
                upd.seq = 0;
                if (win) {
                    final MyGift n = new MyGift();
                    n.uid = 6000000000000L + (random.nextLong() & 0xffffffffL);
                    n.def = d.id;
                    d.upgraded++;
                    n.num = d.upgraded;
                    n.unique = true;
                    n.crafted = true;
                    n.craftAttr = pickCraftModel(d, src.size());
                    n.bd = bd;
                    n.from = selfId();
                    n.comment = "";
                    n.date = now();
                    myGifts.add(n);
                    saveDefs();
                    final Rec r = add(selfId(), true, "");
                    tfill(r, d, n, "c");
                    save();
                    final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
                    un.message = build(r, false);
                    un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
                    un.pts_count = 1;
                    upd.updates.add(un);
                }
                saveMyGifts();
                refreshGifts(account);
                addUsers(upd.users, account);
                log("craft " + src.size() + " -> " + (win ? "success" : "burned"));
                return upd;
            }
            if (req instanceof org.telegram.tgnet.tl.TL_payments.TL_sendStarGiftOffer) {
                final org.telegram.tgnet.tl.TL_payments.TL_sendStarGiftOffer q = (org.telegram.tgnet.tl.TL_payments.TL_sendStarGiftOffer) req;
                final long owner = toId(q.peer);
                Found f = null;
                for (Found x : findAll(q.slug, 0, false)) {
                    if (x.owner == owner) f = x;
                }
                if (f == null) throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
                if (owner == selfId()) throw new IllegalStateException("ERR:STARGIFT_OWNER_INVALID");
                final boolean ton = q.price instanceof TL_stars.TL_starsTonAmount;
                final long amt = q.price == null ? 0 : q.price.amount;
                if (amt <= 0) throw new IllegalStateException("ERR:STARS_AMOUNT_INVALID");
                final String pk = ton ? "gram" : "stars";
                final long bal = prefs().getLong(pk, ton ? 5000000000L : 100000L);
                if (bal < amt) throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                if (ton) setGram(account, bal - amt); else setStars(account, bal - amt);
                tx(account, -amt, ton, "Оффер на подарок " + f.d.title, "", owner);
                final JSONArray a = offersLoad();
                final int id = world().getInt("offer_n", 0) + 1;
                world().edit().putInt("offer_n", id).apply();
                final JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("buyer", selfId());
                o.put("owner", owner);
                o.put("uid", f.m.uid);
                o.put("def", f.d.id);
                o.put("num", f.m.num);
                o.put("bd", f.m.bd);
                o.put("price", amt);
                o.put("ton", ton);
                o.put("exp", now() + Math.max(60, q.duration));
                o.put("st", "p");
                a.put(o);
                offersSave(a);
                final Rec br = add(owner, true, "");
                br.mkind = "offer";
                br.mid = id;
                br.mname = String.valueOf(f.d.id);
                br.mw = f.m.num;
                br.mh = f.m.bd;
                save();
                final long me = selfId();
                final Def od = f.d;
                final MyGift om = f.m;
                if (isOtherProfile(owner)) {
                    Utilities.stageQueue.postRunnable(() -> {
                        synchronized (ButterGramOffline.class) {
                            try {
                                enterProfile(owner);
                                final Rec q2 = add(me, false, "");
                                q2.mkind = "offer";
                                q2.mid = id;
                                q2.mname = String.valueOf(od.id);
                                q2.mw = om.num;
                                q2.mh = om.bd;
                                save();
                                final int slot = slotOf(owner);
                                if (slot >= 0) deliver(slot, q2, true);
                            } catch (Throwable t) {
                                FileLog.e(t);
                            } finally {
                                enter(account);
                            }
                        }
                    }, 400);
                }
                final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
                un.message = build(br, false);
                un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
                un.pts_count = 1;
                final TLRPC.TL_updates upd = new TLRPC.TL_updates();
                upd.updates.add(un);
                addUsers(upd.users, account);
                upd.date = now();
                upd.seq = 0;
                return upd;
            }
            if (req instanceof org.telegram.tgnet.tl.TL_payments.TL_resolveStarGiftOffer) {
                final org.telegram.tgnet.tl.TL_payments.TL_resolveStarGiftOffer q = (org.telegram.tgnet.tl.TL_payments.TL_resolveStarGiftOffer) req;
                Rec rr = null;
                for (Rec x : records) {
                    if (x.id == q.offer_msg_id && "offer".equals(x.mkind)) rr = x;
                }
                final JSONArray a = offersLoad();
                final JSONObject o = rr == null ? null : offerById(a, rr.mid);
                if (o == null || !"p".equals(o.optString("st", "p"))) throw new IllegalStateException("ERR:MESSAGE_ID_INVALID");
                final TLRPC.TL_updates empty = new TLRPC.TL_updates();
                empty.date = now();
                if (o.optInt("exp") <= now()) {
                    o.put("st", "x");
                    offerRefund(o);
                    offersSave(a);
                    offerRefresh(account, o);
                    throw new IllegalStateException("ERR:STARGIFT_OFFER_EXPIRED");
                }
                if (q.decline) {
                    o.put("st", "d");
                    offerRefund(o);
                    offersSave(a);
                    offerRefresh(account, o);
                    return empty;
                }
                final MyGift m = myGiftByUid(o.optLong("uid"));
                final Def d = m == null ? null : defById(m.def);
                if (m == null || d == null || !m.unique) {
                    o.put("st", "d");
                    offerRefund(o);
                    offersSave(a);
                    offerRefresh(account, o);
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                final boolean ton = o.optBoolean("ton");
                final long amt = o.optLong("price");
                final String pk = ton ? "gram" : "stars";
                final Found f = new Found();
                f.m = m;
                f.d = d;
                f.owner = selfId();
                final long buyer = o.optLong("buyer");
                log("offer accept uid=" + m.uid + " seller=" + f.owner + " buyer=" + buyer + " price=" + amt);
                if (buyer == f.owner || !moveGift(account, f, buyer, (ton ? "oT" : "oS") + amt, buyer, true)) {
                    o.put("st", "d");
                    offerRefund(o);
                    offersSave(a);
                    offerRefresh(account, o);
                    throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
                }
                prefs().edit().putLong(pk, prefs().getLong(pk, ton ? 5000000000L : 100000L) + amt).commit();
                tx(account, amt, ton, "Продажа подарка " + d.title, "", buyer);
                o.put("st", "a");
                offersSave(a);
                offerRefresh(account, o);
                return empty;
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    private static boolean canBuy(Def d) {
        if (d.wl == null || d.wl.isEmpty()) return true;
        final long me = selfId();
        for (String x : d.wl.split(",")) {
            if (x.isEmpty()) continue;
            try {
                if (Long.parseLong(x) == me) return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private static boolean listed(MyGift m) {
        return m.resell > 0 || m.resellTon > 0;
    }

    /** Price used for sorting and the shop "from" price (TON is converted at 200 Stars per TON). */
    private static long priceKey(MyGift m) {
        return m.resell > 0 ? m.resell : Math.max(1, m.resellTon / 5_000_000L);
    }

    private static Def defById(long id) {
        for (Def d : defs) {
            if (d.id == id) return d;
        }
        return null;
    }

    private static Def defByName(String name) {
        if (name == null) return null;
        final String n = name.trim();
        for (Def d : defs) {
            if (d.title.equalsIgnoreCase(n) || String.valueOf(d.id).equals(n)) return d;
        }
        return null;
    }

    private static Badge badgeById(long id) {
        if (id == 0) return null;
        for (Badge b : badges) {
            if (b.id == id) return b;
        }
        return null;
    }

    private static Badge badgeByName(String name) {
        if (name == null) return null;
        for (Badge b : badges) {
            if (b.title.equalsIgnoreCase(name.trim())) return b;
        }
        return null;
    }

    // ---------------------------------------------------------------- documents (stickers, emoji)

    /** A document that lives only in the local cache: a .tgs/.png/.webp file or a rendered emoji. */
    private static TLRPC.TL_document makeDoc(int account, long id, String glyph, boolean sparkle, String file) {
        final TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = id;
        d.access_hash = 1;
        d.file_reference = new byte[0];
        d.date = now();
        d.dc_id = 2;
        String ext = "webp";
        d.mime_type = "image/webp";
        File src = null;
        if (file != null && !file.isEmpty() && new File(file).exists()) {
            src = new File(file);
            final String lower = file.toLowerCase();
            if (lower.endsWith(".tgs")) {
                ext = "tgs";
                d.mime_type = "application/x-tgsticker";
            } else {
                ext = "webp";
                d.mime_type = "image/webp";
            }
        }
        final TLRPC.TL_documentAttributeFilename fn = new TLRPC.TL_documentAttributeFilename();
        fn.file_name = "g" + id + "." + ext;
        d.attributes.add(fn);
        if (ext.equals("tgs")) {
            final TLRPC.TL_documentAttributeSticker st = new TLRPC.TL_documentAttributeSticker();
            st.alt = glyph;
            st.stickerset = new TLRPC.TL_inputStickerSetEmpty();
            d.attributes.add(st);
        }
        final TLRPC.TL_documentAttributeImageSize sz = new TLRPC.TL_documentAttributeImageSize();
        sz.w = 512;
        sz.h = 512;
        d.attributes.add(sz);
        final TLRPC.TL_documentAttributeCustomEmoji ce = new TLRPC.TL_documentAttributeCustomEmoji();
        ce.alt = glyph;
        ce.stickerset = new TLRPC.TL_inputStickerSetEmpty();
        ce.free = true;
        ce.text_color = sparkle;
        d.attributes.add(ce);
        try {
            final File out = FileLoader.getInstance(account).getPathToAttach(d, true);
            out.getParentFile().mkdirs();
            final boolean stale = src != null && out.exists() && out.lastModified() < src.lastModified();
            if (!out.exists() || out.length() == 0 || stale) {
                if (src != null) {
                    final boolean isTgs = src.getName().toLowerCase().endsWith(".tgs");
                    final boolean isWebp = src.getName().toLowerCase().endsWith(".webp");
                    final Bitmap decoded = isTgs || isWebp ? null : android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath());
                    if (decoded != null) {
                        final float k = Math.min(1f, 512f / Math.max(decoded.getWidth(), decoded.getHeight()));
                        final Bitmap sc = k < 1f ? Bitmap.createScaledBitmap(decoded, Math.max(1, Math.round(decoded.getWidth() * k)), Math.max(1, Math.round(decoded.getHeight() * k)), true) : decoded;
                        try (FileOutputStream os = new FileOutputStream(out)) {
                            sc.compress(android.os.Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSLESS : Bitmap.CompressFormat.WEBP, 100, os);
                        }
                    } else {
                        boolean gz = !isTgs;
                        if (isTgs) {
                            try (FileInputStream pin = new FileInputStream(src)) {
                                final int b0 = pin.read();
                                final int b1 = pin.read();
                                gz = b0 == 0x1f && b1 == 0x8b;
                            }
                        }
                        try (FileInputStream in = new FileInputStream(src); FileOutputStream fos = new FileOutputStream(out);
                             java.io.OutputStream os = gz ? fos : new java.util.zip.GZIPOutputStream(fos)) {
                            final byte[] buf = new byte[16384];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                os.write(buf, 0, n);
                            }
                        }
                    }
                    copyFile(out, FileLoader.getInstance(account).getPathToAttach(d, false));
                } else {
                    final Bitmap bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
                    final Canvas c = new Canvas(bmp);
                    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setTypeface(Typeface.DEFAULT);
                    p.setTextAlign(Paint.Align.CENTER);
                    p.setTextSize(sparkle ? 170 : 200);
                    p.setColor(0xFFFFFFFF);
                    final Paint.FontMetrics fm = p.getFontMetrics();
                    if (sparkle) {
                        final android.graphics.Path sp = new android.graphics.Path();
                        sp.moveTo(128, 20);
                        sp.quadTo(140, 116, 236, 128);
                        sp.quadTo(140, 140, 128, 236);
                        sp.quadTo(116, 140, 20, 128);
                        sp.quadTo(116, 116, 128, 20);
                        sp.close();
                        c.drawPath(sp, p);
                    } else {
                        c.drawText(glyph, 128, 128 - (fm.ascent + fm.descent) / 2f, p);
                    }
                    try (FileOutputStream os = new FileOutputStream(out)) {
                        bmp.compress(android.os.Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSLESS : Bitmap.CompressFormat.WEBP, 100, os);
                    }
                    bmp.recycle();
                }
            }
            d.size = out.length();
            copyFile(out, FileLoader.getInstance(account).getPathToAttach(d, false));
            {
                // static custom emoji are drawn from document.thumbs, so a document without a thumb stays invisible;
                // an animated sticker is only treated as one (isAnimatedStickerDocument) when it has a thumb too,
                // which is what the profile pattern (static preview) needs
                if (ext.equals("tgs")) {
                    // v50: an inline path thumb is serialized with the document, so it survives the client DB round-trip
                    final TLRPC.TL_photoPathSize pp = new TLRPC.TL_photoPathSize();
                    pp.type = "j";
                    pp.bytes = new byte[]{10, 10, 74, 10};
                    pp.w = 512;
                    pp.h = 512;
                    pp.svgPath = SvgHelper.doPath(SvgHelper.decompress(pp.bytes));
                    d.thumbs.add(pp);
                } else {
                    final TLRPC.TL_photoSize ps = new TLRPC.TL_photoSize();
                    ps.type = "m";
                    ps.w = 512;
                    ps.h = 512;
                    ps.size = (int) out.length();
                    ps.location = new TLRPC.TL_fileLocationToBeDeprecated();
                    ps.location.volume_id = -(id % 2000000000L) - 1000;
                    ps.location.local_id = 7;
                    ps.location.dc_id = 2;
                    final File tf = FileLoader.getInstance(account).getPathToAttach(ps, false);
                    tf.getParentFile().mkdirs();
                    copyFile(out, tf);
                    d.thumbs.add(ps);
                }
            }
            final File fin = FileLoader.getInstance(account).getPathToAttach(d, false);
            if ((!fin.exists() || fin.length() == 0) && docFailLogged.add(id)) {
                log("makeDoc: file missing after build id=" + id + " ext=" + ext + " path=" + fin.getAbsolutePath()
                        + " src=" + (src == null ? "none" : src.getAbsolutePath() + " " + src.length()));
            }
        } catch (Throwable t) {
            FileLog.e(t);
            if (docFailLogged.add(id)) log("makeDoc FAIL id=" + id + " ext=" + ext + ": " + t);
        }
        return d;
    }

    private static final java.util.Set<Long> docFailLogged = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Long, Boolean>());
    private static int getFileLogs;

    // v46: new namespace so the client cannot reuse a stale cached copy of the old pattern documents
    private static final long STATUS_PAT = 11000000000000L;

    // real ids are < 1e12; every status offset is a multiple of 1e12 except v50's 9.5e12
    private static long patBase(long v) {
        if (v >= 10000000000000L && v < 11000000000000L) return v - 9500000000000L;
        return v % 1000000000000L;
    }

    private static TLRPC.Document emojiDoc(int account, long id) {
        final long base = patBase(id);
        for (Def d : defs) {
            if (d.id == base) return makeDoc(account, id, d.glyph, false, d.file);
            if (patternId(d) == base) return makeDoc(account, id, d.glyph, true, d.file);
            for (Attr a : d.attrs) {
                if ((a.kind < 2 || a.kind == 3) && attrDocId(d, a) == base) return makeDoc(account, id, d.glyph, a.kind == 1, a.file);
            }
        }
        for (Badge b : badges) {
            if (b.id == id) return makeDoc(account, b.id, b.glyph, false, b.file);
        }
        final Pack epk = packOfItem(id);
        if (epk != null) return packDoc(account, epk, itemOf(epk, id));
        return makeDoc(account, id, "⭐", false, null);
    }

    private static long attrDocId(Def d, Attr a) {
        return 910000000000L + (d.id % 100000000L) * 1000 + (a.id % 1000);
    }

    private static final String[] LIB_NAMES = {"Rosewood", "Carmine", "Fire Engine", "Seal Brown", "Chestnut", "Coral Red", "Strawberry", "Chocolate", "Mystic Pearl", "Burnt Sienna", "Tomato", "Cappuccino", "Copper", "Carrot Juice", "Persimmon", "Desert Sand", "Orange", "Caramel", "Old Gold", "Mustard", "Satin Gold", "Amber", "Pure Gold", "Light Olive", "Khaki Green", "Lemongrass", "Malachite", "Camo Green", "Pistachio", "Shamrock Green", "Dark Green", "Ranger Green", "Hunter Green", "Mint Green", "Emerald", "Pine Green", "Gunship Green", "Pacific Green", "Tactical Pine", "Jade Green", "Aquamarine", "Pacific Cyan", "Deep Cyan", "Turquoise", "Moonstone", "Sky Blue", "Azure Blue", "Gunmetal", "Celtic Blue", "Sapphire", "Silver Blue", "Indigo Dye", "French Blue", "Navy Blue", "Cobalt Blue", "Marine Blue", "Midnight Blue", "Neon Blue", "Cyberpunk", "Electric Indigo", "Lavender", "Grape", "French Violet", "English Violet", "Purple", "Electric Purple", "Dark Lilac", "Fandango", "Mexican Pink", "Burgundy", "Raspberry", "Black", "Onyx Black", "Rifle Green", "Battleship Grey", "Feldgrau", "Steel Grey", "Roman Silver", "Platinum", "Ivory White"};
    private static final int[] LIB_CENTER = {0xFFB77A77, 0xFFE0574A, 0xFFF05F4F, 0xFF664D45, 0xFFBE6F54, 0xFFDA896B, 0xFFDD8E6F, 0xFFA46E58, 0xFFD08B6D, 0xFFD66F3C, 0xFFE6793E, 0xFFB1907E, 0xFFD08656, 0xFFDB9867, 0xFFE7A75A, 0xFFB39F82, 0xFFD19A3A, 0xFFD09932, 0xFFB58D38, 0xFFD4980D, 0xFFBF9B47, 0xFFDAB345, 0xFFCCAB41, 0xFFC2AF64, 0xFFADB070, 0xFFAEB85A, 0xFF95B457, 0xFF75944D, 0xFF97B07C, 0xFF8AB163, 0xFF516341, 0xFF5F7849, 0xFF8FAE78, 0xFF7ECB82, 0xFF78C585, 0xFF6BA97C, 0xFF558A65, 0xFF6FC793, 0xFF44826B, 0xFF55C49C, 0xFF60B195, 0xFF5ABEA6, 0xFF31B5AA, 0xFF5EC0B8, 0xFF7EB1B4, 0xFF58B4C8, 0xFF5DB1CB, 0xFF4C5D63, 0xFF45B8ED, 0xFF58A3C8, 0xFF80A4B8, 0xFF537991, 0xFF5C9BC4, 0xFF6C9EDD, 0xFF6088CF, 0xFF4E689C, 0xFF5C6985, 0xFF7596F9, 0xFF858FF3, 0xFFA980F3, 0xFFB789E4, 0xFF9D74C1, 0xFFC260E6, 0xFFB186BB, 0xFFAE6CAE, 0xFFCA70C6, 0xFFB17DA5, 0xFFE28AB6, 0xFFE36692, 0xFFA35E66, 0xFFE07B85, 0xFF363738, 0xFF464A4D, 0xFF64695C, 0xFF8C8C85, 0xFF899288, 0xFF97A2AC, 0xFFA3A8B5, 0xFFB2AEA7, 0xFFBAB6B1};
    private static final int[] LIB_EDGE = {0xFF814C52, 0xFFA8383B, 0xFFC43949, 0xFF47362E, 0xFF994838, 0xFFC4654F, 0xFFB75A60, 0xFF74443B, 0xFFB05770, 0xFFB54B2D, 0xFFD44E3F, 0xFF7C6356, 0xFF9D6531, 0xFFC76F4F, 0xFFC5675F, 0xFF7E735B, 0xFFC06F47, 0xFFB77431, 0xFF946925, 0xFFC47712, 0xFF8D7739, 0xFFB1802A, 0xFF987B32, 0xFF887E45, 0xFF6B7D54, 0xFF559345, 0xFF3D9755, 0xFF547341, 0xFF5C814C, 0xFF559345, 0xFF2B452F, 0xFF3C4F3B, 0xFF4B825B, 0xFF459E5A, 0xFF42A171, 0xFF3E7970, 0xFF3D6657, 0xFF3B9C84, 0xFF2F6369, 0xFF3B9977, 0xFF46ABB4, 0xFF3D95BA, 0xFF189599, 0xFF3D928E, 0xFF588390, 0xFF538BC2, 0xFF448BAB, 0xFF2F3B42, 0xFF3886D9, 0xFF5379C2, 0xFF607C91, 0xFF416479, 0xFF37739A, 0xFF5C6EC9, 0xFF5162B8, 0xFF3B4B7A, 0xFF354057, 0xFF6862E4, 0xFF865FD3, 0xFF5B62D8, 0xFF8A5ABC, 0xFF794DA0, 0xFF914ED9, 0xFF875A91, 0xFF844784, 0xFF9662D4, 0xFF8C577A, 0xFFA4588B, 0xFFC9497C, 0xFF6D414A, 0xFFB65980, 0xFF0E0F0F, 0xFF282C2E, 0xFF4B5241, 0xFF6C6C66, 0xFF5E6B63, 0xFF63727C, 0xFF7C808A, 0xFF88847E, 0xFFA19D97};
    private static final int[] LIB_PATTERN = {0xFF551C22, 0xFF4F0100, 0xFF690009, 0xFF0A0605, 0xFF601508, 0xFF891200, 0xFFA90C0C, 0xFF3E0A02, 0xFF9B0526, 0xFF6B0902, 0xFF800B00, 0xFFEBD4C8, 0xFF602901, 0xFF8E2100, 0xFFAD0E00, 0xFF504429, 0xFF9D3907, 0xFF7D3600, 0xFF4F3302, 0xFF7A2500, 0xFF5D3B00, 0xFF7A3100, 0xFF703C00, 0xFF594C04, 0xFF39501B, 0xFF466A07, 0xFF046B06, 0xFF163701, 0xFF28471B, 0xFF126B00, 0xFF000501, 0xFF102209, 0xFF1C491F, 0xFF026B22, 0xFF006532, 0xFF0B4833, 0xFF07261D, 0xFF006149, 0xFF002624, 0xFF044931, 0xFF035F67, 0xFF02648D, 0xFF004F4F, 0xFF11534C, 0xFF164552, 0xFF07609B, 0xFF025074, 0xFF04080A, 0xFF003E85, 0xFF0D45B6, 0xFF15374B, 0xFF031B29, 0xFF073B5C, 0xFF1239A2, 0xFF13247C, 0xFF010821, 0xFF030A18, 0xFF2828BC, 0xFF4318A6, 0xFF3722AB, 0xFF5B10AB, 0xFF3E0A6B, 0xFF4A018A, 0xFF54225F, 0xFF470C47, 0xFF620FB4, 0xFF652852, 0xFF8E054E, 0xFF750230, 0xFF340307, 0xFF890638, 0xFF6C6868, 0xFF000000, 0xFF0F120B, 0xFF2B2A20, 0xFF1C261F, 0xFF334552, 0xFF3F4550, 0xFF3D382D, 0xFF665F52};
    private static final int[] LIB_TEXT = {0xFFEDCACD, 0xFFFFB7AD, 0xFFFFB7A6, 0xFFD4BCB5, 0xFFFEC6B9, 0xFFFFD9D2, 0xFFFFD3D3, 0xFFE4B6AC, 0xFFFEDDE0, 0xFFFFCCB0, 0xFFFFCCBD, 0xFF4A3226, 0xFFF4D8BE, 0xFFFFD7CA, 0xFFFFE4D7, 0xFFF2E5CD, 0xFFFFE1C3, 0xFFFFD9B3, 0xFFFFDD8C, 0xFFFFDE9C, 0xFFFEE4A9, 0xFFFFEDC7, 0xFFFFE5AB, 0xFFF5EBBC, 0xFFD3E6BB, 0xFFD8F2C2, 0xFFC2EFBE, 0xFFCFE8B9, 0xFFD9F2C9, 0xFFD5FBC8, 0xFFBFD1A9, 0xFFB7C4B5, 0xFFD8F5DE, 0xFFBDFFCC, 0xFFB9F9D9, 0xFFD8F5E5, 0xFFB5E0D4, 0xFFC6FFF0, 0xFFB7E6D3, 0xFFBEFEE7, 0xFFC7FDFE, 0xFFB6EFFF, 0xFFD1FFFD, 0xFFBDF8F2, 0xFFDAF5FD, 0xFFCDE8FD, 0xFFB5ECFF, 0xFFB6C5CC, 0xFFC2E7FF, 0xFFC1DEFF, 0xFFC9E4F4, 0xFFC2DCEE, 0xFFC1E3F9, 0xFFD3E1FF, 0xFFC2D3F5, 0xFFBBCBF2, 0xFFBFCCE0, 0xFFCFDDFF, 0xFFE0D9FF, 0xFFD8D8FF, 0xFFE8D1FF, 0xFFE0BDFE, 0xFFEBC7FF, 0xFFE6C7ED, 0xFFF3CBF3, 0xFFEBCEFF, 0xFFF0C4E2, 0xFFFFC7EB, 0xFFFFD6E6, 0xFFE7BCC0, 0xFFFFD6E6, 0xFF8C8F91, 0xFF9EA1A2, 0xFFC3C7BD, 0xFFCFCEC4, 0xFFDEE9E1, 0xFFDFE4E8, 0xFFDADFE2, 0xFFE9E7E2, 0xFFF5F4F2};

    private static void fillAttrs(int account, Def d, ArrayList<TL_stars.StarGiftAttribute> out) {
        boolean any = false;
        for (Attr a : d.attrs) {
            if (a.kind == 0) {
                out.add(modelAttr(account, d, a));
                any = true;
            }
        }
        if (!any) out.add(modelAttr(account, d, null));
        any = false;
        for (Attr a : d.attrs) {
            if (a.kind == 1) {
                out.add(patternAttr(account, d, a));
                any = true;
            }
        }
        if (!any) out.add(patternAttr(account, d, null));
        any = false;
        for (Attr a : d.attrs) {
            if (a.kind == 2) {
                out.add(backdropAttr(d, a));
                any = true;
            }
        }
        if (!any) {
            for (int k = 0; k < LIB_NAMES.length; k++) out.add(backdropAttr(d, libAttr(k)));
        }
    }

    private static Attr libAttr(int i) {
        final Attr a = new Attr();
        a.id = 500 + i;
        a.kind = 2;
        a.name = LIB_NAMES[i];
        a.center = LIB_CENTER[i] & 0xFFFFFF;
        a.edge = LIB_EDGE[i] & 0xFFFFFF;
        a.pattern = LIB_PATTERN[i] & 0xFFFFFF;
        a.text = LIB_TEXT[i] & 0xFFFFFF;
        return a;
    }

    private static int attrCount(Def d, int kind) {
        int n = 0;
        for (Attr a : d.attrs) {
            if (a.kind == kind) n++;
        }
        return n == 0 ? (kind == 2 ? LIB_NAMES.length : 1) : n;
    }

    private static void setRarity(TL_stars.StarGiftAttribute at, int permille) {
        final TL_stars.TL_starGiftAttributeRarity r = new TL_stars.TL_starGiftAttributeRarity();
        r.permille = permille;
        at.rarity = r;
    }

    private static void setTier(TL_stars.StarGiftAttribute at, int tier) {
        switch (tier) {
            case 2:
                at.rarity = new TL_stars.TL_starGiftAttributeRarityRare();
                break;
            case 3:
                at.rarity = new TL_stars.TL_starGiftAttributeRarityEpic();
                break;
            case 4:
                at.rarity = new TL_stars.TL_starGiftAttributeRarityLegendary();
                break;
            default:
                at.rarity = new TL_stars.TL_starGiftAttributeRarityUncommon();
        }
    }

    private static TL_stars.starGiftAttributeModel modelAttr(int account, Def d, Attr am) {
        final TL_stars.starGiftAttributeModel model = new TL_stars.starGiftAttributeModel();
        if (am != null) {
            model.name = am.name;
            model.document = makeDoc(account, attrDocId(d, am), d.glyph, false, am.file);
        } else {
            model.name = d.title;
            model.document = makeDoc(account, d.id, d.glyph, false, d.file);
        }
        if (am != null && am.kind == 3) {
            setTier(model, am.rarity);
        } else {
            setRarity(model, am != null && am.rarity > 0 ? am.rarity : Math.max(1, 1000 / attrCount(d, 0)));
        }
        return model;
    }

    private static TL_stars.starGiftAttributePattern patternAttr(int account, Def d, Attr ap) {
        final TL_stars.starGiftAttributePattern pat = new TL_stars.starGiftAttributePattern();
        if (ap != null) {
            pat.name = ap.name;
            pat.document = makeDoc(account, attrDocId(d, ap), d.glyph, true, ap.file);
        } else {
            pat.name = "Sparkles";
            pat.document = makeDoc(account, patternId(d), d.glyph, true, d.file);
        }
        setRarity(pat, ap != null && ap.rarity > 0 ? ap.rarity : Math.max(1, 1000 / attrCount(d, 1)));
        return pat;
    }

    private static TL_stars.starGiftAttributeBackdrop backdropAttr(Def d, Attr ab) {
        final TL_stars.starGiftAttributeBackdrop bd = new TL_stars.starGiftAttributeBackdrop();
        bd.name = ab.name;
        bd.backdrop_id = (int) (ab.id % 100000) + 100;
        bd.center_color = ab.center;
        bd.edge_color = ab.edge;
        bd.pattern_color = ab.pattern;
        bd.text_color = ab.text;
        setRarity(bd, ab.rarity > 0 ? ab.rarity : Math.max(1, 1000 / attrCount(d, 2)));
        return bd;
    }

    private static Attr pickAttr(Def d, int kind, java.util.Random rr) {
        final ArrayList<Attr> l = new ArrayList<>();
        for (Attr a : d.attrs) {
            if (a.kind == kind) l.add(a);
        }
        if (l.isEmpty() && kind == 2) {
            return libAttr(rr.nextInt(LIB_NAMES.length));
        }
        return l.isEmpty() ? null : l.get(rr.nextInt(l.size()));
    }

    private static long patternId(Def d) {
        return d.id + 3100000000L;
    }

    // ---------------------------------------------------------------- gifts

    private static TL_stars.TL_starGift starGiftOf(int account, Def d) {
        final TL_stars.TL_starGift g = new TL_stars.TL_starGift();
        g.id = d.id;
        g.title = d.title;
        g.sticker = makeDoc(account, d.id, d.glyph, false, d.file);
        g.stars = d.price;
        g.require_premium = d.prem;
        g.convert_stars = Math.max(1, d.price * 8 / 10);
        if (d.upgrade > 0) {
            g.can_upgrade = true;
            g.upgrade_stars = d.upgrade;
        }
        if (d.supply > 0) {
            g.limited = true;
            g.availability_total = d.supply;
            g.availability_remains = Math.max(0, d.supply - d.sold);
            g.sold_out = d.sold >= d.supply;
            g.first_sale_date = now() - 86400;
        }
        final TLRPC.Peer rb = releasedBy(d);
        if (rb != null) {
            g.released_by = rb;
            g.flags |= 32;
        }
        if (d.auc) {
            final Auc ax = aucLoad(d.id);
            final int total = aucTotal(d);
            g.auction = true;
            g.auction_slug = aucSlug(d);
            g.gifts_per_round = d.aucPer;
            g.auction_start_date = d.aucStart;
            g.limited = true;
            g.availability_total = total;
            g.availability_remains = Math.max(0, total - ax.issued);
            g.sold_out = ax.ended;
            g.first_sale_date = Math.min(now(), d.aucStart);
            int models = 0;
            for (Attr x : d.attrs) {
                if (x.kind == 0) models++;
            }
            g.upgrade_variants = Math.max(models, 1);
        }
        long cnt = 0;
        long minP = Long.MAX_VALUE;
        for (MyGift x : myGifts) {
            if (x.unique && x.def == d.id && listed(x)) {
                cnt++;
                minP = Math.min(minP, priceKey(x));
            }
        }
        try {
            for (long pid : allProfiles()) {
                if (pid == selfId()) continue;
                final JSONArray pa = new JSONArray(prefsOf(pid).getString("mygifts", "[]"));
                for (int i = 0; i < pa.length(); i++) {
                    final JSONObject o = pa.getJSONObject(i);
                    if (!o.optBoolean("unique") || o.optLong("def") != d.id) continue;
                    final long rs = o.optLong("resell", 0);
                    final long rt = o.optLong("resellTon", 0);
                    if (rs <= 0 && rt <= 0) continue;
                    cnt++;
                    minP = Math.min(minP, rs > 0 ? rs : Math.max(1, rt / 5_000_000L));
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (cnt > 0) {
            g.availability_resale = cnt;
            g.resell_min_stars = minP;
            g.flags |= 16;
        }
        return g;
    }

    private static TL_stars.TL_starGiftUnique uniqueOf(int account, Def d, MyGift m) {
        final TL_stars.TL_starGiftUnique g = new TL_stars.TL_starGiftUnique();
        g.id = m.uid;
        g.gift_id = d.id;
        g.title = d.title;
        g.num = m.num;
        g.slug = d.title.replace(" ", "") + "-" + m.num;
        g.owner_id = peer(selfId());
        g.flags |= 1;
        if (m.wallet) {
            g.owner_address = walletAddr();
            g.gift_address = nftAddr(m.uid);
            g.flags |= 4 | 8;
        }
        if (m.resellTon > 0) {
            final TL_stars.TL_starsTonAmount ta = new TL_stars.TL_starsTonAmount();
            ta.amount = m.resellTon;
            g.resell_amount = new ArrayList<>();
            g.resell_amount.add(ta);
            g.resale_ton_only = true;
        } else if (m.resell > 0) {
            g.resell_amount = new ArrayList<>();
            g.resell_amount.add(TL_stars.StarsAmount.ofStars(m.resell));
        }
        long viewer = slotId(account);
        if (viewer < 0) viewer = legacyId();
        if (viewer != selfId()) {
            g.offer_min_stars = 10;
            g.flags |= 1 << 13;
        }
        g.crafted = m.crafted;
        if (!m.crafted && d.craft) {
            g.craft_chance_permille = Math.min(900, d.craftPct * 10);
            g.flags |= 1 << 16;
        }
        g.availability_issued = Math.max(m.num, d.upgraded);
        g.availability_total = d.supply > 0 ? d.supply : 100000;
        final TLRPC.Peer rb = releasedBy(d);
        if (rb != null) {
            g.released_by = rb;
            g.flags |= 32;
        }

        final java.util.Random rr = new java.util.Random(m.uid * 31 + m.num);
        Attr am = pickAttr(d, 0, rr);
        if (m.crafted && m.craftAttr != 0) {
            for (Attr ca : d.attrs) {
                if (ca.kind == 3 && ca.id == m.craftAttr) am = ca;
            }
        }
        Attr ap = pickAttr(d, 1, rr);
        Attr ab = pickAttr(d, 2, rr);
        final Attr om = attrOfId(d, m.aM, 0);
        if (om != null) am = om;
        final Attr op = attrOfId(d, m.aP, 1);
        if (op != null) ap = op;
        if (m.aB > 0) {
            final Attr ob = attrOfId(d, m.aB, 2);
            if (ob != null) ab = ob;
        } else if (m.aB < 0 && -m.aB - 1 < LIB_NAMES.length) {
            ab = libAttr((int) (-m.aB - 1));
        }

        g.attributes.add(modelAttr(account, d, am));
        g.attributes.add(patternAttr(account, d, ap));
        final TL_stars.starGiftAttributeBackdrop bd = backdropAttr(d, ab != null ? ab : libAttr(Math.abs(m.bd) % LIB_NAMES.length));
        g.attributes.add(bd);
        if (m.keep) {
            final TL_stars.starGiftAttributeOriginalDetails od = new TL_stars.starGiftAttributeOriginalDetails();
            if (!m.hidden) {
                od.sender_id = peer(m.from == 0 ? selfId() : m.from);
                od.flags |= 1;
            }
            od.recipient_id = peer(selfId());
            od.date = m.date;
            if (m.comment != null && !m.comment.isEmpty()) {
                od.message = new TLRPC.TL_textWithEntities();
                od.message.text = m.comment;
                od.flags |= 2;
            }
            g.attributes.add(od);
        }
        return g;
    }

    private static ArrayList<TL_stars.SavedStarGift> savedGifts(int account) {
        final ArrayList<TL_stars.SavedStarGift> out = new ArrayList<>();
        final java.util.HashMap<TL_stars.SavedStarGift, MyGift> pins = new java.util.HashMap<>();
        for (MyGift m : myGifts) {
            if (m.chat != scopeChat) continue;
            if (m.wallet && !m.wkeep) continue;
            final Def d = defById(m.def);
            if (d == null) continue;
            final TL_stars.TL_savedStarGift s = new TL_stars.TL_savedStarGift();
            s.date = m.date;
            s.saved_id = m.uid;
            s.flags |= 1 << 11;
            s.msg_id = msgOf(m);
            s.flags |= 8;
            if (!m.hidden) {
                s.from_id = peer(m.from == 0 ? BOT_ID : m.from);
                s.flags |= 2;
            } else {
                s.name_hidden = true;
                s.flags |= 1;
            }
            if (m.comment != null && !m.comment.isEmpty()) {
                s.message = new TLRPC.TL_textWithEntities();
                s.message.text = m.comment;
                s.flags |= 4;
            }
            s.unsaved = m.unsaved;
            s.pinned_to_top = m.pinned;
            final ArrayList<Integer> cids = collIdsOf(m.uid);
            if (!cids.isEmpty()) {
                s.collection_id = cids;
                s.flags |= 1 << 15;
            }
            if (m.unique) {
                s.gift = uniqueOf(account, d, m);
                s.gift_num = m.num;
                s.flags |= 1 << 19;
                if (!m.crafted && d.craft) {
                    s.can_craft_at = 1;
                    s.flags |= 1 << 20;
                }
            } else {
                s.gift = starGiftOf(account, d);
                if (m.aucNum > 0) {
                    s.gift_num = m.aucNum;
                    s.flags |= 1 << 19;
                    if (m.paid > 0) ((TL_stars.TL_starGift) s.gift).stars = m.paid;
                }
                s.convert_stars = Math.max(1, d.price * 8 / 10);
                s.flags |= 16;
                if (d.upgrade > 0) {
                    s.can_upgrade = true;
                    final long pre = prepaidOf(m.uid);
                    if (pre > 0) {
                        s.upgrade_stars = pre;
                        s.flags |= 1 << 6;
                    }
                }
            }
            out.add(s);
            pins.put(s, m);
        }
        java.util.Collections.sort(out, (x, y) -> {
            final MyGift a = pins.get(x);
            final MyGift b = pins.get(y);
            if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
            if (a.pinned) return Integer.compare(a.pin, b.pin);
            return 0;
        });
        return out;
    }

    // ---------------------------------------------------------------- third-party verification

    private static JSONObject verMap() {
        try {
            return new JSONObject(world().getString("ver", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static long verifierIcon() {
        Badge b = badgeById(prefs().getLong("badge", 0));
        if (b == null && !badges.isEmpty()) b = badges.get(0);
        if (b == null) {
            b = new Badge();
            b.id = 7300000000L + world().getInt("badge_counter", 0);
            world().edit().putInt("badge_counter", world().getInt("badge_counter", 0) + 1).apply();
            b.title = "Gift Studio";
            b.desc = "Verified by Gift Studio";
            badges.add(b);
            saveBadges();
        }
        return b.id;
    }

    private static long verIconOf(long peer) {
        final JSONObject o = verMap().optJSONObject(String.valueOf(peer));
        return o == null || badgeById(o.optLong("icon", 0)) == null ? 0 : o.optLong("icon", 0);
    }

    private static org.telegram.tgnet.tl.TL_bots.BotVerification verOf(long peer) {
        final long icon = verIconOf(peer);
        if (icon == 0) return null;
        final JSONObject o = verMap().optJSONObject(String.valueOf(peer));
        final org.telegram.tgnet.tl.TL_bots.BotVerification bv = new org.telegram.tgnet.tl.TL_bots.BotVerification();
        bv.bot_id = BOT_ID;
        bv.icon = icon;
        bv.description = new TLRPC.TL_textWithEntities();
        bv.description.text = o.optString("desc", "");
        return bv;
    }

    private static org.telegram.tgnet.tl.TL_bots.TL_botVerifierSettings verifierSettings() {
        final org.telegram.tgnet.tl.TL_bots.TL_botVerifierSettings vs = new org.telegram.tgnet.tl.TL_bots.TL_botVerifierSettings();
        vs.icon = verifierIcon();
        vs.company = "Gift Studio";
        vs.can_modify_custom_description = true;
        vs.flags |= 2;
        return vs;
    }

    // ---------------------------------------------------------------- stories

    private static final class Story {
        int id;
        int date;
        int expire;
        boolean pinned;
        String caption = "";
        String mx = "";
        String mkind = "";
        String mpath = "";
        String mname = "";
        String mmime = "";
        int mw;
        int mh;
        long mid;
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Story> stories = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static void loadStories() {
        try {
            stories.clear();
            final JSONArray arr = new JSONArray(storyPrefs().getString("stories", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.getJSONObject(i);
                final Story st = new Story();
                st.id = o.getInt("id");
                st.date = o.getInt("date");
                st.expire = o.getInt("expire");
                st.pinned = o.optBoolean("pinned", false);
                st.caption = o.optString("caption", "");
                st.mkind = o.optString("mkind", "");
                st.mx = o.optString("mx");
                st.mpath = o.optString("mpath", "");
                st.mname = o.optString("mname", "");
                st.mmime = o.optString("mmime", "");
                st.mw = o.optInt("mw", 0);
                st.mh = o.optInt("mh", 0);
                st.mid = o.optLong("mid", 0);
                stories.add(st);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void saveStories() {
        try {
            final JSONArray arr = new JSONArray();
            for (Story st : stories) {
                final JSONObject o = new JSONObject();
                o.put("id", st.id);
                o.put("date", st.date);
                o.put("expire", st.expire);
                o.put("pinned", st.pinned);
                o.put("caption", st.caption);
                o.put("mkind", st.mkind);
                o.put("mx", st.mx);
                o.put("mpath", st.mpath);
                o.put("mname", st.mname);
                o.put("mmime", st.mmime);
                o.put("mw", st.mw);
                o.put("mh", st.mh);
                o.put("mid", st.mid);
                arr.put(o);
            }
            storyPrefs().edit().putString("stories", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static org.telegram.tgnet.tl.TL_stories.StoryItem storyItem(Story st) {
        final org.telegram.tgnet.tl.TL_stories.TL_storyItem si = new org.telegram.tgnet.tl.TL_stories.TL_storyItem();
        si.id = st.id;
        si.date = st.date;
        si.expire_date = st.expire;
        si.out = true;
        si.pinned = st.pinned;
        si.isPublic = !world().contains("audience:"+storyOwner()+":"+st.id);
        si.views = viewStats(storyOwner(),st.id);
        si.flags |= 8;
        if (!st.caption.isEmpty()) {
            si.caption = st.caption;
            si.flags |= 1;
        }
        final Rec tmp = new Rec();
        tmp.id = st.id;
        tmp.date = st.date;
        tmp.out = true;
        tmp.text = st.caption;
        tmp.peer = storyOwner();
        tmp.mkind = st.mkind;
        tmp.mx = st.mx;
        tmp.mpath = st.mpath;
        tmp.mname = st.mname;
        tmp.mmime = st.mmime;
        tmp.mw = st.mw;
        tmp.mh = st.mh;
        tmp.mid = st.mid;
        final TLRPC.Message msg = build(tmp, false);
        si.media = msg.media != null ? msg.media : new TLRPC.TL_messageMediaEmpty();
        return si;
    }

    private static org.telegram.tgnet.tl.TL_stories.TL_peerStories myPeerStories(long viewer) {
        final org.telegram.tgnet.tl.TL_stories.TL_peerStories ps = new org.telegram.tgnet.tl.TL_stories.TL_peerStories();
        ps.peer = peerOf(storyOwner());
        boolean out = viewer == storyOwner() || storyOwner()<0 && managesStories(storyOwner());
        int maxRead = world().getInt("read:"+viewer+":"+storyOwner(),0);
        for (Story st : stories) {
            if (st.expire <= now() || !mayView(st,viewer)) continue;
            final org.telegram.tgnet.tl.TL_stories.StoryItem sit = storyItem(st);
            if (sit instanceof org.telegram.tgnet.tl.TL_stories.TL_storyItem) ((org.telegram.tgnet.tl.TL_stories.TL_storyItem) sit).out = out;
            applyReaction(sit,storyOwner(),viewer);
            ps.stories.add(sit);
            if (out) maxRead = Math.max(maxRead, st.id);
        }
        ps.max_read_id = maxRead;
        return ps;
    }

    private static final class Found {
        long owner;
        MyGift m;
        Def d;
    }

    private static String slugOf(Def d, MyGift m) {
        return d.title.replace(" ", "") + "-" + m.num;
    }

    private static Found scanSlug(String slug, long defId, boolean onlyResale) {
        for (MyGift m : myGifts) {
            if (!m.unique) continue;
            final Def d = defById(m.def);
            if (d == null) continue;
            if (slug != null && !slugOf(d, m).equalsIgnoreCase(slug)) continue;
            if (defId != 0 && d.id != defId) continue;
            if (onlyResale && !listed(m)) continue;
            final Found f = new Found();
            f.m = m;
            f.d = d;
            return f;
        }
        return null;
    }

    private static ArrayList<Found> findAll(String slug, long defId, boolean onlyResale) {
        final ArrayList<Found> out = new ArrayList<>();
        for (long pid : allProfiles()) {
            final ArrayList<Found> part = pid == selfId() ? scanAll(slug, defId, onlyResale) : asProfile(pid, () -> scanAll(slug, defId, onlyResale));
            for (Found f : part) {
                f.owner = pid;
                out.add(f);
            }
        }
        return out;
    }

    private static ArrayList<Found> scanAll(String slug, long defId, boolean onlyResale) {
        final ArrayList<Found> out = new ArrayList<>();
        for (MyGift m : new ArrayList<>(myGifts)) {
            if (!m.unique) continue;
            final Def d = defById(m.def);
            if (d == null) continue;
            if (slug != null && !slugOf(d, m).equalsIgnoreCase(slug)) continue;
            if (defId != 0 && d.id != defId) continue;
            if (onlyResale && !listed(m)) continue;
            final Found f = new Found();
            f.m = m;
            f.d = d;
            out.add(f);
        }
        return out;
    }

    private static TL_stars.TL_starGiftUnique uniqueFor(int account, Found f) {
        return f.owner == selfId() ? uniqueOf(account, f.d, f.m) : asProfile(f.owner, () -> uniqueOf(account, f.d, f.m));
    }

    private static void moveGift(int account, Found f, long buyer) {
        moveGift(account, f, buyer, null, 0, false);
    }


    private static String pendMsg = "";
    private static boolean pendHide = false;
    private static long pendFrom = 0;

    private static boolean moveGift(int account, Found f, long buyer, String type, long other, boolean mine) {
        final MyGift c = new MyGift();
        c.uid = f.m.uid;
        c.def = f.m.def;
        c.num = f.m.num;
        c.unique = true;
        c.bd = f.m.bd;
        c.crafted = f.m.crafted;
        c.craftAttr = f.m.craftAttr;
        c.aucNum = f.m.aucNum;
        c.aM = f.m.aM;
        c.aP = f.m.aP;
        c.aB = f.m.aB;
        c.from = pendFrom != 0 ? pendFrom : f.owner;
        c.comment = pendMsg;
        c.hidden = pendHide;
        c.keep = !pendMsg.isEmpty();
        pendMsg = "";
        pendHide = false;
        pendFrom = 0;
        c.date = now();
        // the saved list of the active profile must be written first, otherwise the reload below would drop changes
        saveMyGifts();
        final boolean ok = moveRaw(f.owner, buyer, f.m.uid, c);
        log("moveGift " + f.m.uid + " " + f.owner + " -> " + buyer + " ok=" + ok);
        if (!ok) return false;
        refreshGifts(account, f.owner, buyer);
        if (type != null) giftEvent(account, f.d, f.m, other, type, mine);
        return true;
    }

    private static void refreshGifts(int account, long... extra) {
        refreshGifts(account);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                final StarsController sc = StarsController.getInstance(account);
                for (long x : extra) sc.invalidateProfileGifts(x);
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    // ---------------------------------------------------------------- auctions

    private static final class Bid {
        long pid;
        long amt;
        int date;
        long to;
        boolean hide;
        String msg = "";
    }

    private static final class Won {
        long pid;
        long to;
        int date;
        long amt;
        int round;
        int pos;
        int num;
        boolean hide;
        String msg = "";
    }

    private static final class Auc {
        int ver = 1;
        int done;
        boolean ended;
        int endedAt;
        int issued;
        long sum;
        int cnt;
        final ArrayList<Bid> bids = new ArrayList<>();
        final ArrayList<Won> won = new ArrayList<>();
        final ArrayList<Long> returned = new ArrayList<>();
    }

    private static int aucTotal(Def d) {
        return Math.max(1, d.aucRounds) * Math.max(1, d.aucPer);
    }

    private static int aucEndDate(Def d) {
        return d.aucStart + d.aucRounds * d.aucDur;
    }

    private static String aucSlug(Def d) {
        return "ag" + d.id;
    }

    private static Def aucDefBySlug(String slug) {
        if (slug == null) return null;
        for (Def d : defs) {
            if (d.auc && aucSlug(d).equalsIgnoreCase(slug)) return d;
        }
        return null;
    }

    private static Auc aucLoad(long id) {
        final Auc a = new Auc();
        try {
            final JSONObject o = new JSONObject(world().getString("auc_" + id, "{}"));
            a.ver = o.optInt("ver", 1);
            a.done = o.optInt("done", 0);
            a.ended = o.optBoolean("ended", false);
            a.endedAt = o.optInt("endedAt", 0);
            a.issued = o.optInt("issued", 0);
            a.sum = o.optLong("sum", 0);
            a.cnt = o.optInt("cnt", 0);
            final JSONArray bb = o.optJSONArray("bids");
            if (bb != null) {
                for (int i = 0; i < bb.length(); i++) {
                    final JSONObject x = bb.getJSONObject(i);
                    final Bid b = new Bid();
                    b.pid = x.getLong("pid");
                    b.amt = x.getLong("amt");
                    b.date = x.optInt("date", 0);
                    b.to = x.optLong("to", 0);
                    b.hide = x.optBoolean("hide", false);
                    b.msg = x.optString("msg", "");
                    a.bids.add(b);
                }
            }
            final JSONArray ww = o.optJSONArray("won");
            if (ww != null) {
                for (int i = 0; i < ww.length(); i++) {
                    final JSONObject x = ww.getJSONObject(i);
                    final Won w = new Won();
                    w.pid = x.getLong("pid");
                    w.to = x.optLong("to", 0);
                    w.date = x.optInt("date", 0);
                    w.amt = x.optLong("amt", 0);
                    w.round = x.optInt("round", 1);
                    w.pos = x.optInt("pos", 1);
                    w.num = x.optInt("num", 1);
                    w.hide = x.optBoolean("hide", false);
                    w.msg = x.optString("msg", "");
                    a.won.add(w);
                }
            }
            final JSONArray rr = o.optJSONArray("ret");
            if (rr != null) {
                for (int i = 0; i < rr.length(); i++) {
                    a.returned.add(rr.getLong(i));
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return a;
    }

    private static void aucSave(long id, Auc a) {
        try {
            final JSONObject o = new JSONObject();
            o.put("ver", a.ver);
            o.put("done", a.done);
            o.put("ended", a.ended);
            o.put("endedAt", a.endedAt);
            o.put("issued", a.issued);
            o.put("sum", a.sum);
            o.put("cnt", a.cnt);
            final JSONArray bb = new JSONArray();
            for (Bid b : a.bids) {
                final JSONObject x = new JSONObject();
                x.put("pid", b.pid);
                x.put("amt", b.amt);
                x.put("date", b.date);
                x.put("to", b.to);
                x.put("hide", b.hide);
                x.put("msg", b.msg);
                bb.put(x);
            }
            o.put("bids", bb);
            final JSONArray ww = new JSONArray();
            for (Won w : a.won) {
                final JSONObject x = new JSONObject();
                x.put("pid", w.pid);
                x.put("to", w.to);
                x.put("date", w.date);
                x.put("amt", w.amt);
                x.put("round", w.round);
                x.put("pos", w.pos);
                x.put("num", w.num);
                x.put("hide", w.hide);
                x.put("msg", w.msg);
                ww.put(x);
            }
            o.put("won", ww);
            final JSONArray rr = new JSONArray();
            for (Long p : a.returned) {
                rr.put(p.longValue());
            }
            o.put("ret", rr);
            world().edit().putString("auc_" + id, o.toString()).apply();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static ArrayList<Bid> aucSorted(Auc a) {
        final ArrayList<Bid> l = new ArrayList<>(a.bids);
        java.util.Collections.sort(l, (x, y) -> {
            if (x.amt != y.amt) return x.amt > y.amt ? -1 : 1;
            return Integer.compare(x.date, y.date);
        });
        return l;
    }

    private static Bid aucBidOf(Auc a, long pid) {
        for (Bid b : a.bids) {
            if (b.pid == pid) return b;
        }
        return null;
    }

    private static String aucStatus(Def d) {
        final Auc a = aucLoad(d.id);
        final int t = now();
        if (a.ended) {
            return "Завершён. Выдано подарков: " + a.issued + " из " + aucTotal(d);
        }
        if (t < d.aucStart) {
            return "Старт через " + Math.max(1, (d.aucStart - t + 59) / 60) + " мин";
        }
        return "Идёт раунд " + Math.min(d.aucRounds, a.done + 1) + " из " + d.aucRounds + " · ставок: " + a.bids.size() + " · выдано: " + a.issued + " из " + aucTotal(d);
    }

    private static TL_stars.StarGiftAuctionState aucStateOf(Def d, Auc a) {
        if (a.ended) {
            final TL_stars.TL_starGiftAuctionStateFinished f = new TL_stars.TL_starGiftAuctionStateFinished();
            f.start_date = d.aucStart;
            f.end_date = a.endedAt > 0 ? a.endedAt : aucEndDate(d);
            f.average_price = a.cnt > 0 ? a.sum / a.cnt : 0;
            return f;
        }
        final TL_stars.TL_starGiftAuctionState st = new TL_stars.TL_starGiftAuctionState();
        st.version = a.ver;
        st.start_date = d.aucStart;
        st.end_date = aucEndDate(d);
        st.min_bid_amount = d.aucMin;
        final ArrayList<Bid> sorted = aucSorted(a);
        for (int i = 0; i < sorted.size(); i++) {
            final TL_stars.TL_AuctionBidLevel lv = new TL_stars.TL_AuctionBidLevel();
            lv.pos = i + 1;
            lv.amount = sorted.get(i).amt;
            lv.date = sorted.get(i).date;
            st.bid_levels.add(lv);
            if (i < 3) st.top_bidders.add(sorted.get(i).pid);
        }
        final int round = Math.min(d.aucRounds, a.done + 1);
        st.next_round_at = d.aucStart + round * d.aucDur;
        st.last_gift_num = a.issued;
        st.gifts_left = Math.max(0, aucTotal(d) - a.issued);
        st.current_round = round;
        st.total_rounds = d.aucRounds;
        final TL_stars.TL_starGiftAuctionRound rd = new TL_stars.TL_starGiftAuctionRound();
        rd.num = 1;
        rd.duration = d.aucDur;
        st.rounds.add(rd);
        return st;
    }

    private static TL_stars.TL_StarGiftAuctionUserState aucUserState(Def d, Auc a, long pid) {
        final TL_stars.TL_StarGiftAuctionUserState us = new TL_stars.TL_StarGiftAuctionUserState();
        int acq = 0;
        for (Won w : a.won) {
            if (w.pid == pid) acq++;
        }
        us.acquired_count = acq;
        final Bid b = aucBidOf(a, pid);
        if (b != null) {
            us.flags |= 1;
            us.bid_amount = b.amt;
            us.bid_date = b.date;
            us.peer = peer(b.to == 0 ? pid : b.to);
            us.min_bid_amount = b.amt;
        } else if (a.returned.contains(pid)) {
            us.returned = true;
            us.flags |= 2;
        }
        return us;
    }

    private static void pushBalance(long pid, long v) {
        final int slot = slotOf(pid);
        if (slot < 0) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                StarsController.getInstance(slot).updateBalance(TL_stars.StarsAmount.ofStars(v));
                StarsController.getInstance(slot).invalidateTransactions(true);
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    private static void aucCredit(long pid, long amt, String title) {
        asProfile(pid, () -> {
            final long v = Math.max(0, prefs().getLong("stars", 100000L) + amt);
            prefs().edit().putLong("stars", v).apply();
            tx(0, amt, false, title, "", pid);
            pushBalance(pid, v);
            return 0;
        });
    }

    private static MyGift aucNewGift(Def d, Won w) {
        final MyGift mg = new MyGift();
        mg.uid = 6000000000000L + (random.nextLong() & 0xffffffffL);
        mg.def = d.id;
        mg.num = w.num;
        mg.aucNum = w.num;
        mg.paid = w.amt;
        mg.from = w.pid;
        mg.comment = w.msg == null ? "" : w.msg;
        mg.hidden = w.hide;
        mg.date = now();
        mg.bd = random.nextInt(BACKDROPS.length);
        return mg;
    }

    /** Puts a won gift (and its service message) into one local profile. */
    private static void aucGrant(long ownerPid, Def d, MyGift mg, long peerId, boolean out, boolean addToProfile, int num) {
        asProfile(ownerPid, () -> {
            if (addToProfile) {
                myGifts.add(mg);
                saveMyGifts();
            }
            final Rec r = add(peerId, out, "");
            r.mkind = "sgift";
            r.mid = mg.uid;
            r.mname = String.valueOf(d.id);
            r.mmime = mg.comment == null ? "" : mg.comment;
            r.mpath = mg.hidden ? "h" : "";
            r.mw = num;
            r.mh = 1;
            save();
            final int slot = slotOf(ownerPid);
            if (slot >= 0) {
                post(slot, () -> deliver(slot, r, !out), 400);
                if (addToProfile) refreshGifts(slot);
            }
            return 0;
        });
    }

    private static void aucAward(Def d, Won w) {
        final long to = w.to == 0 ? w.pid : w.to;
        if (isProfile(to)) {
            aucGrant(to, d, aucNewGift(d, w), w.pid, to == w.pid, true, w.num);
        }
        if (to != w.pid && isProfile(w.pid)) {
            aucGrant(w.pid, d, aucNewGift(d, w), to, true, false, w.num);
        }
    }

    private static void aucRound(Def d, Auc a) {
        final int round = a.done + 1;
        final int roundEnd = d.aucStart + round * d.aucDur;
        final ArrayList<Bid> sorted = aucSorted(a);
        final int room = Math.max(0, aucTotal(d) - a.issued);
        int pos = 0;
        for (Bid b : sorted) {
            if (pos >= d.aucPer || pos >= room) break;
            pos++;
            a.issued++;
            d.sold++;
            final Won w = new Won();
            w.pid = b.pid;
            w.to = b.to;
            w.date = roundEnd;
            w.amt = b.amt;
            w.round = round;
            w.pos = pos;
            w.num = a.issued;
            w.hide = b.hide;
            w.msg = b.msg;
            a.won.add(w);
            a.sum += b.amt;
            a.cnt++;
            a.bids.remove(b);
            a.returned.remove(Long.valueOf(b.pid));
            aucAward(d, w);
        }
        a.done = round;
        if (round >= d.aucRounds || a.issued >= aucTotal(d)) {
            for (Bid b : new ArrayList<>(a.bids)) {
                aucCredit(b.pid, b.amt, "Возврат ставки: " + d.title);
                if (!a.returned.contains(b.pid)) a.returned.add(b.pid);
            }
            a.bids.clear();
            a.ended = true;
            a.endedAt = roundEnd;
        }
    }

    /** Closes every round that is over. Returns true when something changed. */
    private static boolean aucSettle(Def d) {
        if (!d.auc) return false;
        synchronized (ButterGramOffline.class) {
            final Auc a = aucLoad(d.id);
            if (a.ended) return false;
            final int t = now();
            boolean changed = false;
            while (!a.ended && t >= d.aucStart + (a.done + 1) * d.aucDur) {
                aucRound(d, a);
                changed = true;
            }
            if (changed) {
                a.ver++;
                aucSave(d.id, a);
                saveDefs();
            }
            return changed;
        }
    }

    private static void aucPush(Def d) {
        final Auc a = aucLoad(d.id);
        for (int slot = 0; slot < 10; slot++) {
            try {
                final long pid = slotId(slot);
                if (pid < 0 || !UserConfig.getInstance(slot).isClientActivated()) continue;
                final TL_update.TL_updateStarGiftAuctionState us = new TL_update.TL_updateStarGiftAuctionState();
                us.gift_id = d.id;
                us.state = aucStateOf(d, a);
                final TL_update.TL_updateStarGiftAuctionUserState uu = new TL_update.TL_updateStarGiftAuctionUserState();
                uu.gift_id = d.id;
                uu.user_state = aucUserState(d, a, pid);
                final TLRPC.TL_updates upd = new TLRPC.TL_updates();
                upd.updates.add(us);
                upd.updates.add(uu);
                upd.date = now();
                upd.seq = 0;
                final int s2 = slot;
                Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(s2).processUpdates(upd, false));
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
        refreshAuctionShop();
    }

    private static void refreshAuctionShop() {
        AndroidUtilities.runOnUIThread(() -> {
            for (int slot = 0; slot < 10; slot++) {
                try {
                    if (UserConfig.getInstance(slot).isClientActivated()) {
                        StarsController.getInstance(slot).invalidateStarGifts();
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        });
    }

    private static long aucLastTick;
    private static final java.util.HashSet<Long> aucTimers = new java.util.HashSet<>();

    private static void aucTick() {
        boolean any = false;
        for (Def d : defs) {
            if (d.auc) {
                any = true;
                break;
            }
        }
        if (!any) return;
        final long t = System.currentTimeMillis();
        if (t - aucLastTick < 1000) return;
        aucLastTick = t;
        for (Def d : defs) {
            if (!d.auc) continue;
            if (aucSettle(d)) aucPush(d);
            aucArm(d);
        }
    }

    private static void aucArm(Def d) {
        synchronized (aucTimers) {
            if (aucTimers.contains(d.id)) return;
            final Auc a = aucLoad(d.id);
            if (a.ended) return;
            aucTimers.add(d.id);
            final int next = d.aucStart + (a.done + 1) * d.aucDur;
            final long delay = Math.max(1, next - now() + 1) * 1000L;
            final long id = d.id;
            Utilities.stageQueue.postRunnable(() -> {
                synchronized (aucTimers) {
                    aucTimers.remove(id);
                }
                try {
                    final Def cur = defById(id);
                    if (cur != null && cur.auc) {
                        if (aucSettle(cur)) aucPush(cur);
                        aucArm(cur);
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }, delay);
        }
    }

    /** Returns every active bid and switches the auction off. */
    private static void aucStop(Def d) {
        synchronized (ButterGramOffline.class) {
            final Auc a = aucLoad(d.id);
            if (!a.ended) {
                for (Bid b : a.bids) {
                    aucCredit(b.pid, b.amt, "Возврат ставки: " + d.title);
                }
            }
            world().edit().remove("auc_" + d.id).apply();
            d.auc = false;
            saveDefs();
        }
    }

    private static Def aucDef(long giftId) {
        final Def d = defById(giftId);
        if (d == null || !d.auc) throw new IllegalStateException("ERR:GIFT_AUCTION_INVALID");
        return d;
    }

    /** Validates a bid and returns how many Stars it costs on top of the current one. */
    private static long aucCheckBid(Def d, Auc a, long pid, long amount) {
        if (a.ended) throw new IllegalStateException("ERR:GIFT_AUCTION_FINISHED");
        if (now() < d.aucStart) throw new IllegalStateException("ERR:GIFT_AUCTION_NOT_STARTED");
        if (amount < d.aucMin) throw new IllegalStateException("ERR:BID_AMOUNT_TOO_SMALL");
        final Bid cur = aucBidOf(a, pid);
        if (cur != null && amount <= cur.amt) throw new IllegalStateException("ERR:BID_AMOUNT_TOO_SMALL");
        return cur == null ? amount : amount - cur.amt;
    }

    private static TLObject answerAuction(int account, TLObject req) {
        if (req instanceof org.telegram.tgnet.tl.TL_payments.TL_getStarGiftAuctionState) {
            final org.telegram.tgnet.tl.TL_payments.TL_getStarGiftAuctionState q = (org.telegram.tgnet.tl.TL_payments.TL_getStarGiftAuctionState) req;
            Def d = null;
            if (q.auction instanceof TL_stars.TL_inputStarGiftAuction) {
                d = defById(((TL_stars.TL_inputStarGiftAuction) q.auction).gift_id);
            } else if (q.auction instanceof TL_stars.TL_inputStarGiftAuctionSlug) {
                d = aucDefBySlug(((TL_stars.TL_inputStarGiftAuctionSlug) q.auction).slug);
            }
            if (d == null || !d.auc) throw new IllegalStateException("ERR:GIFT_AUCTION_INVALID");
            if (aucSettle(d)) aucPush(d);
            final Auc a = aucLoad(d.id);
            final org.telegram.tgnet.tl.TL_payments.TL_StarGiftAuctionState res = new org.telegram.tgnet.tl.TL_payments.TL_StarGiftAuctionState();
            res.gift = starGiftOf(account, d);
            res.state = aucStateOf(d, a);
            res.user_state = aucUserState(d, a, selfId());
            res.timeout = 3;
            res.users = new ArrayList<>();
            res.chats = new ArrayList<>();
            addUsers(res.users, account);
            return res;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_payments.TL_getStarGiftActiveAuctions) {
            final org.telegram.tgnet.tl.TL_payments.TL_starGiftActiveAuctions res = new org.telegram.tgnet.tl.TL_payments.TL_starGiftActiveAuctions();
            for (Def d : defs) {
                if (!d.auc) continue;
                if (aucSettle(d)) aucPush(d);
                final Auc a = aucLoad(d.id);
                if (a.ended || aucBidOf(a, selfId()) == null) continue;
                final TL_stars.TL_StarGiftActiveAuctionState as = new TL_stars.TL_StarGiftActiveAuctionState();
                as.gift = starGiftOf(account, d);
                as.state = aucStateOf(d, a);
                as.user_state = aucUserState(d, a, selfId());
                res.auctions.add(as);
            }
            addUsers(res.users, account);
            return res;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_payments.TL_getStarGiftAuctionAcquiredGifts) {
            final Def d = aucDef(((org.telegram.tgnet.tl.TL_payments.TL_getStarGiftAuctionAcquiredGifts) req).gift_id);
            final Auc a = aucLoad(d.id);
            final org.telegram.tgnet.tl.TL_payments.TL_StarGiftAuctionAcquiredGifts res = new org.telegram.tgnet.tl.TL_payments.TL_StarGiftAuctionAcquiredGifts();
            for (Won w : a.won) {
                if (w.pid != selfId()) continue;
                final TL_stars.TL_StarGiftAuctionAcquiredGift g = new TL_stars.TL_StarGiftAuctionAcquiredGift();
                g.peer = peer(w.to == 0 ? w.pid : w.to);
                g.date = w.date;
                g.bid_amount = w.amt;
                g.round = w.round;
                g.pos = w.pos;
                g.gift_num = w.num;
                g.flags |= 4;
                g.name_hidden = w.hide;
                if (w.hide) g.flags |= 1;
                if (w.msg != null && !w.msg.isEmpty()) {
                    g.message = new TLRPC.TL_textWithEntities();
                    g.message.text = w.msg;
                    g.flags |= 2;
                }
                res.gifts.add(g);
            }
            addUsers(res.users, account);
            return res;
        }
        if (req instanceof TLRPC.TL_payments_getPaymentForm && ((TLRPC.TL_payments_getPaymentForm) req).invoice instanceof TLRPC.TL_inputInvoiceStarGiftAuctionBid) {
            final TLRPC.TL_inputInvoiceStarGiftAuctionBid bi = (TLRPC.TL_inputInvoiceStarGiftAuctionBid) ((TLRPC.TL_payments_getPaymentForm) req).invoice;
            final Def d = aucDef(bi.gift_id);
            if (aucSettle(d)) aucPush(d);
            final long delta = aucCheckBid(d, aucLoad(d.id), selfId(), bi.bid_amount);
            final TLRPC.TL_payments_paymentFormStarGift form = new TLRPC.TL_payments_paymentFormStarGift();
            form.form_id = 4000000000L + random.nextInt(1000000000);
            form.invoice = new TLRPC.TL_invoice();
            form.invoice.currency = "XTR";
            final TLRPC.TL_labeledPrice lp = new TLRPC.TL_labeledPrice();
            lp.label = d.title;
            lp.amount = delta;
            form.invoice.prices.add(lp);
            return form;
        }
        if (req instanceof TL_stars.TL_payments_sendStarsForm && ((TL_stars.TL_payments_sendStarsForm) req).invoice instanceof TLRPC.TL_inputInvoiceStarGiftAuctionBid) {
            final TLRPC.TL_inputInvoiceStarGiftAuctionBid bi = (TLRPC.TL_inputInvoiceStarGiftAuctionBid) ((TL_stars.TL_payments_sendStarsForm) req).invoice;
            final Def d = aucDef(bi.gift_id);
            if (aucSettle(d)) aucPush(d);
            synchronized (ButterGramOffline.class) {
                final Auc a = aucLoad(d.id);
                final long me = selfId();
                final long delta = aucCheckBid(d, a, me, bi.bid_amount);
                final long bal = prefs().getLong("stars", 100000L);
                if (bal < delta) throw new IllegalStateException("ERR:BALANCE_TOO_LOW");
                setStars(account, bal - delta);
                tx(account, -delta, false, "Ставка на аукционе: " + d.title, "", me);
                Bid b = aucBidOf(a, me);
                if (b == null) {
                    b = new Bid();
                    b.pid = me;
                    b.to = bi.peer == null || isSelfPeer(bi.peer) ? me : toId(bi.peer);
                    b.hide = bi.hide_name;
                    b.msg = bi.message != null && bi.message.text != null ? bi.message.text : "";
                    a.bids.add(b);
                }
                b.amt = bi.bid_amount;
                b.date = now();
                a.returned.remove(Long.valueOf(me));
                a.ver++;
                aucSave(d.id, a);
            }
            aucPush(d);
            final TLRPC.TL_payments_paymentResult pr = new TLRPC.TL_payments_paymentResult();
            pr.updates = new TLRPC.TL_updates();
            return pr;
        }
        return null;
    }

    private static TLObject answerMarket(int account, TLObject req) {
        final TLObject offr = answerOffers(account, req);
        if (offr != null) return offr;
        final TLObject coll = answerCollections(account, req);
        if (coll != null) return coll;
        if (req instanceof TL_stars.getUniqueStarGift) {
            final ArrayList<Found> l = findAll(((TL_stars.getUniqueStarGift) req).slug, 0, false);
            if (l.isEmpty()) throw new IllegalStateException("ERR:STARGIFT_SLUG_INVALID");
            final TL_stars.TL_payments_uniqueStarGift r = new TL_stars.TL_payments_uniqueStarGift();
            r.gift = uniqueFor(account, l.get(0));
            if (l.get(0).m.unsaved && l.get(0).owner != selfId()) {
                r.gift.owner_id = null;
                r.gift.flags = (r.gift.flags & ~1) | 2;
                r.gift.owner_name = prefsOf(l.get(0).owner).getString("name", "");
            }
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TL_stars.updateStarGiftPrice) {
            final TL_stars.updateStarGiftPrice q = (TL_stars.updateStarGiftPrice) req;
            final MyGift m = giftByInput(q.stargift);
            if (m == null) throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
            m.resell = 0;
            m.resellTon = 0;
            if (q.resell_amount instanceof TL_stars.TL_starsTonAmount) {
                m.resellTon = Math.max(0, q.resell_amount.amount);
            } else if (q.resell_amount != null) {
                m.resell = Math.max(0, q.resell_amount.amount);
            }
            saveMyGifts();
            refreshGifts(account);
            log("resell price " + m.uid + " = " + m.resell);
            final TLRPC.TL_updates u = new TLRPC.TL_updates();
            addUsers(u.users, account);
            u.date = now();
            return u;
        }
        if (req instanceof TL_stars.getResaleStarGifts) {
            final TL_stars.getResaleStarGifts q = (TL_stars.getResaleStarGifts) req;
            final ArrayList<Found> l = findAll(null, q.gift_id, true);
            java.util.Collections.sort(l, (x, y) -> q.sort_by_num ? Integer.compare(x.m.num, y.m.num) : Long.compare(priceKey(x.m), priceKey(y.m)));
            final TL_stars.resaleStarGifts r = new TL_stars.resaleStarGifts();
            final java.util.HashSet<Long> fModel = new java.util.HashSet<>(), fPat = new java.util.HashSet<>();
            final java.util.HashSet<Integer> fBd = new java.util.HashSet<>();
            for (TL_stars.StarGiftAttributeId fa : q.attributes) {
                if (fa instanceof TL_stars.starGiftAttributeIdModel) fModel.add(fa.document_id);
                else if (fa instanceof TL_stars.starGiftAttributeIdPattern) fPat.add(fa.document_id);
                else if (fa instanceof TL_stars.starGiftAttributeIdBackdrop) fBd.add(fa.backdrop_id);
            }
            final java.util.LinkedHashMap<Long, TL_stars.starGiftAttributeModel> allM = new java.util.LinkedHashMap<>();
            final java.util.LinkedHashMap<Long, TL_stars.starGiftAttributePattern> allP = new java.util.LinkedHashMap<>();
            final java.util.LinkedHashMap<Integer, TL_stars.starGiftAttributeBackdrop> allB = new java.util.LinkedHashMap<>();
            final java.util.HashMap<String, Integer> cnt = new java.util.HashMap<>();
            for (Found f : l) {
                final TL_stars.TL_starGiftUnique ug = uniqueFor(account, f);
                long gm = 0, gp = 0;
                int gb = Integer.MIN_VALUE;
                for (TL_stars.StarGiftAttribute at : ug.attributes) {
                    if (at instanceof TL_stars.starGiftAttributeModel) {
                        gm = ((TL_stars.starGiftAttributeModel) at).document.id;
                        allM.put(gm, (TL_stars.starGiftAttributeModel) at);
                    } else if (at instanceof TL_stars.starGiftAttributePattern) {
                        gp = ((TL_stars.starGiftAttributePattern) at).document.id;
                        allP.put(gp, (TL_stars.starGiftAttributePattern) at);
                    } else if (at instanceof TL_stars.starGiftAttributeBackdrop) {
                        gb = ((TL_stars.starGiftAttributeBackdrop) at).backdrop_id;
                        allB.put(gb, (TL_stars.starGiftAttributeBackdrop) at);
                    }
                }
                cnt.merge("m" + gm, 1, Integer::sum);
                cnt.merge("p" + gp, 1, Integer::sum);
                cnt.merge("b" + gb, 1, Integer::sum);
                if (!fModel.isEmpty() && !fModel.contains(gm)) continue;
                if (!fPat.isEmpty() && !fPat.contains(gp)) continue;
                if (!fBd.isEmpty() && !fBd.contains(gb)) continue;
                r.gifts.add(ug);
            }
            r.count = r.gifts.size();
            r.attributes.addAll(allM.values());
            r.attributes.addAll(allP.values());
            r.attributes.addAll(allB.values());
            long ah = 17;
            for (Long k : allM.keySet()) ah = ah * 31 + k;
            for (Long k : allP.keySet()) ah = ah * 31 + k;
            for (Integer k : allB.keySet()) ah = ah * 31 + k;
            r.attributes_hash = ah;
            for (Long k : allM.keySet()) {
                final TL_stars.starGiftAttributeCounter ct = new TL_stars.starGiftAttributeCounter();
                final TL_stars.starGiftAttributeIdModel ci = new TL_stars.starGiftAttributeIdModel();
                ci.document_id = k;
                ct.attribute = ci;
                ct.count = cnt.getOrDefault("m" + k, 0);
                r.counters.add(ct);
            }
            for (Long k : allP.keySet()) {
                final TL_stars.starGiftAttributeCounter ct = new TL_stars.starGiftAttributeCounter();
                final TL_stars.starGiftAttributeIdPattern ci = new TL_stars.starGiftAttributeIdPattern();
                ci.document_id = k;
                ct.attribute = ci;
                ct.count = cnt.getOrDefault("p" + k, 0);
                r.counters.add(ct);
            }
            for (Integer k : allB.keySet()) {
                final TL_stars.starGiftAttributeCounter ct = new TL_stars.starGiftAttributeCounter();
                final TL_stars.starGiftAttributeIdBackdrop ci = new TL_stars.starGiftAttributeIdBackdrop();
                ci.backdrop_id = k;
                ct.attribute = ci;
                ct.count = cnt.getOrDefault("b" + k, 0);
                r.counters.add(ct);
            }
            addUsers(r.users, account);
            return r;
        }
        return null;
    }

    private static TLObject answerStory(int account, TLObject req) {
        final long viewer = selfId();
        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_canSendStory) {
            final org.telegram.tgnet.tl.TL_stories.canSendStoryCount r = new org.telegram.tgnet.tl.TL_stories.canSendStoryCount();
            r.count_remains = 100;
            return r;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_sendStory) {
            final org.telegram.tgnet.tl.TL_stories.TL_stories_sendStory q = (org.telegram.tgnet.tl.TL_stories.TL_stories_sendStory) req;
            final Rec tmp = mediaRec(selfId(), q.media, q.caption);
            records.remove(tmp);
            save();
            final Story st = new Story();
            st.id = storyPrefs().getInt("story_counter", 0) + 1;
            storyPrefs().edit().putInt("story_counter", st.id).apply();
            st.date = now();
            st.expire = st.date + (q.period > 0 ? q.period : 86400);
            st.pinned = q.pinned;
            st.caption = q.caption == null ? "" : q.caption;
            st.mkind = tmp.mkind;
            st.mx = tmp.mx;
            st.mpath = tmp.mpath;
            st.mname = tmp.mname;
            st.mmime = tmp.mmime;
            st.mw = tmp.mw;
            st.mh = tmp.mh;
            st.mid = tmp.mid;
            setAudience(st, q.privacy_rules);
            stories.add(st);
            saveStories();
            log("story posted " + st.id + " kind=" + st.mkind);
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            final TL_update.TL_updateStoryID uid = new TL_update.TL_updateStoryID();
            uid.id = st.id;
            uid.random_id = q.random_id;
            upd.updates.add(uid);
            final org.telegram.tgnet.tl.TL_stories.TL_updateStory us = new org.telegram.tgnet.tl.TL_stories.TL_updateStory();
            us.peer = peerOf(storyOwner());
            us.story = storyItem(st);
            upd.updates.add(us);
            addUsers(upd.users, account);
            upd.date = now();
            return upd;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getAllStories) {

            final org.telegram.tgnet.tl.TL_stories.TL_stories_allStories r = new org.telegram.tgnet.tl.TL_stories.TL_stories_allStories();
            r.state = "s" + stories.size();
            if (!stories.isEmpty()) {
                TL_stories.TL_peerStories own = myPeerStories(selfId());
                if (!own.stories.isEmpty()) r.peer_stories.add(own);
            }
            for (long opid : allProfiles()) {
                if (opid == selfId()) continue;
                final org.telegram.tgnet.tl.TL_stories.TL_peerStories ops = inStories(opid, () -> {

                    return stories.isEmpty() ? null : myPeerStories(viewer);
                });
                if (ops != null && !ops.stories.isEmpty()) r.peer_stories.add(ops);
            }
            for (Chat chat:chats) {
                if (!prefsOf(-chat.id).contains("stories")) continue;
                TL_stories.TL_peerStories channel=inStories(-chat.id,()->myPeerStories(viewer));
                if (!channel.stories.isEmpty()) r.peer_stories.add(channel);
            }
            addChats(r.chats);
            r.count = r.peer_stories.size();
            r.stealth_mode = new org.telegram.tgnet.tl.TL_stories.TL_storiesStealthMode();
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getPeerStories) {

            final org.telegram.tgnet.tl.TL_stories.TL_stories_peerStories r = new org.telegram.tgnet.tl.TL_stories.TL_stories_peerStories();
            final long pid = toId(((org.telegram.tgnet.tl.TL_stories.TL_stories_getPeerStories) req).peer);
            if (pid == selfId() || isSelfPeer(((org.telegram.tgnet.tl.TL_stories.TL_stories_getPeerStories) req).peer)) {
                r.stories = myPeerStories(selfId());
            } else if (pid<0) {
                memberChat(-pid,false);
                r.stories=inStories(pid,()->myPeerStories(viewer));
                addChats(r.chats);
            } else if (isOtherProfile(pid)) {
                r.stories = inStories(pid, () -> {

                    return myPeerStories(viewer);
                });
            } else {
                final org.telegram.tgnet.tl.TL_stories.TL_peerStories ps = new org.telegram.tgnet.tl.TL_stories.TL_peerStories();
                ps.peer = peer(pid);
                r.stories = ps;
            }
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getStoriesByID
                || req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getPinnedStories
                || req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getStoriesArchive) {
            final org.telegram.tgnet.tl.TL_stories.TL_stories_stories r = new org.telegram.tgnet.tl.TL_stories.TL_stories_stories();
            final TLRPC.InputPeer ip = req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getStoriesByID
                    ? ((org.telegram.tgnet.tl.TL_stories.TL_stories_getStoriesByID) req).peer
                    : req instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_getPinnedStories
                    ? ((org.telegram.tgnet.tl.TL_stories.TL_stories_getPinnedStories) req).peer
                    : ((org.telegram.tgnet.tl.TL_stories.TL_stories_getStoriesArchive) req).peer;
            long owner = toId(ip);
            if (owner<0) { memberChat(-owner,false); addChats(r.chats); }
            else if (!isProfile(owner) && owner != viewer) return r;
            if (!managesStories(owner) && req instanceof TL_stories.TL_stories_getStoriesArchive) throw failure("CHAT_ADMIN_REQUIRED");
            inStories(owner, () -> {
                int offset=0, limit=0;
                if (req instanceof TL_stories.TL_stories_getPinnedStories) {
                    offset=((TL_stories.TL_stories_getPinnedStories)req).offset_id;
                    limit=((TL_stories.TL_stories_getPinnedStories)req).limit;
                } else if (req instanceof TL_stories.TL_stories_getStoriesArchive) {
                    offset=((TL_stories.TL_stories_getStoriesArchive)req).offset_id;
                    limit=((TL_stories.TL_stories_getStoriesArchive)req).limit;
                }
                for (int i=stories.size()-1;i>=0;i--) {
                    Story st=stories.get(i);
                    if (!mayView(st,viewer)) continue;
                    if (req instanceof TL_stories.TL_stories_getStoriesByID && !((TL_stories.TL_stories_getStoriesByID)req).id.contains(st.id)) continue;
                    if (req instanceof TL_stories.TL_stories_getPinnedStories && !st.pinned) continue;
                    r.count++;
                    if (offset>0 && st.id>=offset || limit>0 && r.stories.size()>=limit) continue;
                    TL_stories.StoryItem item=storyItem(st);
                    item.out=owner==viewer;
                    applyReaction(item,owner,viewer);
                    r.stories.add(item);
                }
                return true;
            });
            addUsers(r.users,account);
            return r;
        }
        return null;
    }

    private static final class Chat {
        long id;
        String title = "";
        String about = "";
        String username = "";
        boolean broadcast;
        long owner;
        int date;
        int pts = 1;
        final ArrayList<Long> members = new ArrayList<>();
        final ArrayList<Long> admins = new ArrayList<>();
    }

    private static boolean isAdmin(Chat c, long pid) {
        return c.owner == pid || c.admins.contains(pid);
    }

    private static TLRPC.TL_chatAdminRights rightsFor(Chat c, long pid) {
        String rights=world().getString("admin:"+c.id+":"+pid,"");
        if (pid!=c.owner && !rights.isEmpty()) {
            SerializedData in=unpack(rights);
            return TLRPC.TL_chatAdminRights.TLdeserialize(in,in.readInt32(true),true);
        }
        final TLRPC.TL_chatAdminRights r = fullRights();
        r.manage_topics = true;
        if (c.owner != pid) {
            r.add_admins = false;
            r.change_info = false;
        }
        return r;
    }

    private static void checkPost(long to) {
        if (to >= 0) return;
        final Chat c = chatById(-to);
        if (c == null || !sees(c,selfId()) || (c.broadcast && (!isAdmin(c, selfId()) || !rightsFor(c,selfId()).post_messages))) {
            throw new IllegalStateException("ERR:CHAT_WRITE_FORBIDDEN");
        }
    }

    /** Sends the up to date channel object to another logged-in profile (rights, title...). */
    private static void pushTo(int account, Chat c, long q) {
        if (!isOtherProfile(q)) return;
        Utilities.stageQueue.postRunnable(() -> {
            synchronized (ButterGramOffline.class) {
                try {
                    enterProfile(q);
                    final int slot = slotOf(q);
                    if (slot >= 0) {
                        final TLRPC.TL_updates upd = chatUpdates(c, null, slot);
                        Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(slot).processUpdates(upd, false));
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    enter(account);
                }
            }
        }, 200);
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Chat> chats = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static ArrayList<Chat> parseChats(String js, long defOwner) {
        final ArrayList<Chat> out = new ArrayList<>();
        try {
            final JSONArray arr = new JSONArray(js);
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.getJSONObject(i);
                final Chat c = new Chat();
                c.id = o.getLong("id");
                c.title = o.optString("title", "");
                c.about = o.optString("about", "");
                c.username = o.optString("username", "");
                c.broadcast = o.optBoolean("broadcast", false);
                c.owner = o.optLong("owner", defOwner);
                c.date = o.optInt("date", now());
                c.pts = o.optInt("pts", 1);
                final JSONArray ma = o.optJSONArray("members");
                if (ma != null) {
                    for (int k = 0; k < ma.length(); k++) c.members.add(ma.getLong(k));
                }
                final JSONArray aa = o.optJSONArray("admins");
                if (aa != null) {
                    for (int k = 0; k < aa.length(); k++) c.admins.add(aa.getLong(k));
                }
                out.add(c);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return out;
    }

    private static JSONObject chatJson(Chat c) throws Exception {
        final JSONObject o = new JSONObject();
        o.put("id", c.id);
        o.put("title", c.title);
        o.put("about", c.about);
        o.put("username", c.username);
        o.put("broadcast", c.broadcast);
        o.put("owner", c.owner);
        o.put("date", c.date);
        o.put("pts", c.pts);
        final JSONArray ma = new JSONArray();
        for (long m : c.members) ma.put(m);
        o.put("members", ma);
        final JSONArray aa = new JSONArray();
        for (long m : c.admins) aa.put(m);
        o.put("admins", aa);
        return o;
    }

    private static ArrayList<Chat> allChats() {
        if (world().getString("gchats", null) == null) {
            // one-time migration: chats used to live in the profile that created them
            final JSONArray merged = new JSONArray();
            try {
                for (long pid : allProfiles()) {
                    for (Chat c : parseChats(prefsOf(pid).getString("chats", "[]"), pid)) merged.put(chatJson(c));
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            world().edit().putString("gchats", merged.toString()).apply();
        }
        return parseChats(world().getString("gchats", "[]"), 0);
    }

    private static boolean sees(Chat c, long pid) {
        return c.owner == pid || c.members.contains(pid);
    }

    private static Chat globalChat(long id) {
        for (Chat c : allChats()) {
            if (c.id == id) return c;
        }
        return null;
    }

    private static void loadChats() {
        chats.clear();
        for (Chat c : allChats()) {
            if (sees(c, selfId())) chats.add(c);
        }
    }

    private static void saveChats() {
        saveChats(true);
    }

    private static void putGlobal(Chat c) {
        try {
            final JSONArray arr = new JSONArray();
            for (Chat g : allChats()) {
                if (g.id != c.id) arr.put(chatJson(g));
            }
            arr.put(chatJson(c));
            world().edit().putString("gchats", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void saveChats(boolean merge) {
        try {
            final JSONArray arr = new JSONArray();
            final ArrayList<Chat> old = allChats();
            for (Chat g : old) {
                if (!sees(g, selfId())) arr.put(chatJson(g));
            }
            for (Chat c : chats) {
                for (Chat g : old) {
                    if (merge && g.id == c.id) {
                        for (long m : g.members) {
                            if (!c.members.contains(m)) c.members.add(m);
                        }
                    }
                }
                arr.put(chatJson(c));
            }
            world().edit().putString("gchats", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static Chat chatById(long id) {
        for (Chat c : chats) {
            if (c.id == id) return c;
        }
        return globalChat(id);
    }

    private static Chat chatByUsername(String un) {
        if (un == null || un.isEmpty()) return null;
        final String u = un.replace("@", "");
        for (Chat c : chats) {
            if (!c.username.isEmpty() && c.username.equalsIgnoreCase(u)) return c;
        }
        return null;
    }

    private static TLRPC.Peer peerOf(long id) {
        if (id < 0) {
            final TLRPC.TL_peerChannel p = new TLRPC.TL_peerChannel();
            p.channel_id = -id;
            return p;
        }
        return peer(id);
    }

    private static long channelIdOf(TLRPC.InputChannel ic) {
        return ic instanceof TLRPC.TL_inputChannel ? ic.channel_id : 0;
    }

    private static TLRPC.ChatPhoto chatPhotoOf(long key) {
        final long pid = avaId(key);
        if (pid == 0 || !avaFile(key).exists()) {
            return new TLRPC.TL_chatPhotoEmpty();
        }
        final TLRPC.TL_chatPhoto cp = new TLRPC.TL_chatPhoto();
        cp.photo_id = pid;
        cp.dc_id = 2;
        cp.photo_small = new TLRPC.TL_fileLocationToBeDeprecated();
        cp.photo_small.volume_id = -pid;
        cp.photo_small.local_id = 'a';
        cp.photo_big = new TLRPC.TL_fileLocationToBeDeprecated();
        cp.photo_big.volume_id = -pid;
        cp.photo_big.local_id = 'c';
        return cp;
    }

    private static TLRPC.TL_chatAdminRights fullRights() {
        final TLRPC.TL_chatAdminRights r = new TLRPC.TL_chatAdminRights();
        r.change_info = true;
        r.post_messages = true;
        r.edit_messages = true;
        r.delete_messages = true;
        r.ban_users = true;
        r.invite_users = true;
        r.pin_messages = true;
        r.add_admins = true;
        r.manage_topics = r.post_stories = r.edit_stories = r.delete_stories = true;
        return r;
    }

    private static TLRPC.TL_channel channelOf(Chat c) {
        final TLRPC.TL_channel ch = new TLRPC.TL_channel();
        ch.id = c.id;
        ch.access_hash = 1;
        ch.flags |= 1 << 13;
        ch.title = c.title;
        ch.date = c.date;
        ch.creator = c.owner == selfId();
        ch.broadcast = c.broadcast;
        ch.megagroup = !c.broadcast;
        ch.forum = forum(c.id);
        ch.forum_tabs = world().getBoolean("tabs:" + c.id, false);
        ch.signatures = world().getBoolean("sign:" + c.id, false);
        ch.has_link = linked(c.id) != 0;
        ch.join_request = world().getBoolean("approval:"+c.id,false);
        ch.noforwards = world().getBoolean("protected:"+c.id,false);
        ch.left = !sees(c,selfId());
        ch.slowmode_enabled = world().getInt("slow:" + c.id, 0) > 0;
        ch.photo = chatPhotoOf(-c.id);
        ch.participants_count = 1 + c.members.size();
        ch.flags |= 1 << 17;
        if (isAdmin(c, selfId())) {
            ch.admin_rights = rightsFor(c, selfId());
            ch.flags |= 1 << 14;
        }
        ch.default_banned_rights = restrictions(c.id, 0);
        ch.flags |= 1 << 18;
        ch.bot_verification_icon = verIconOf(-c.id);
        if (ch.bot_verification_icon != 0) ch.flags2 |= 1 << 13;
        if (!c.username.isEmpty()) {
            ch.username = c.username;
            ch.flags |= 1 << 6;
        }
        return ch;
    }

    private static void addChats(ArrayList<TLRPC.Chat> to) {
        for (Chat c : chats) {
            to.add(channelOf(c));
        }
    }

    private static Rec lastMessageOf(long peerId) {
        return lastOf(peerId);
    }

    private static long newChatId() {
        final long n = world().getLong("chat_counter", 0) + 1;
        world().edit().putLong("chat_counter", n).apply();
        return 3000000000L + n;
    }

    private static Chat createChat(String title, String about, boolean broadcast, ArrayList<Long> members) {
        final Chat c = new Chat();
        c.id = newChatId();
        c.title = title == null || title.trim().isEmpty() ? (broadcast ? "Канал" : "Группа") : title.trim();
        c.about = about == null ? "" : about;
        c.broadcast = broadcast;
        c.date = now();
        c.owner = selfId();
        if (members != null) c.members.addAll(members);
        chats.add(c);
        saveChats();
        return c;
    }

    private static Rec createRec(Chat c) {
        final Rec r = add(-c.id, true, c.title);
        r.mkind = "chcreate";
        save();
        return r;
    }

    private static TLRPC.TL_updates chatUpdates(Chat c, Rec r, int account) {
        final TLRPC.TL_updates upd = new TLRPC.TL_updates();
        final TL_update.TL_updateChannel uc = new TL_update.TL_updateChannel();
        uc.channel_id = c.id;
        upd.updates.add(uc);
        if (r != null) {
            final TL_update.TL_updateNewChannelMessage un = new TL_update.TL_updateNewChannelMessage();
            un.message = build(r, false);
            un.pts = ++c.pts;
            un.pts_count = 1;
            saveChats();
            upd.updates.add(un);
        }
        upd.chats.add(channelOf(c));
        addUsers(upd.users, account);
        upd.date = now();
        upd.seq = 0;
        return upd;
    }

    private static void notifyMember(int account, Chat c, long q) {
        if (!isOtherProfile(q)) return;
        Utilities.stageQueue.postRunnable(() -> {
            synchronized (ButterGramOffline.class) {
                try {
                    enterProfile(q);
                    boolean has = false;
                    for (Rec x : records) {
                        if (x.peer == -c.id) has = true;
                    }
                    if (!has) {
                        final Rec r = add(-c.id, false, c.title);
                        r.mkind = "chcreate";
                        r.from = c.owner;
                        save();
                        final int slot = slotOf(q);
                        if (slot >= 0) deliver(slot, r, true);
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    enter(account);
                }
            }
        }, 200);
    }

    private static void crossChat(int account, Rec mine, Chat c) {
        final long from = selfId();
        final ArrayList<Long> to = new ArrayList<>(c.members);
        if (!to.contains(c.owner)) to.add(c.owner);
        to.remove(Long.valueOf(from));
        for (long q : to) {
            if (!isOtherProfile(q)) continue;
            Utilities.stageQueue.postRunnable(() -> {
                synchronized (ButterGramOffline.class) {
                    try {
                        enterProfile(q);
                        Chat current=globalChat(c.id);
                        if (current==null || !sees(current,q)) return;
                        final Rec r = add(-c.id, false, mine.text);
                        r.from = from;
                        r.date = mine.date;
                        r.id = mine.id;
                        if (prefs().getInt("mid",0)<mine.id) prefs().edit().putInt("mid",mine.id).apply();
                        r.topic = mine.topic;
                        r.reply = mine.reply;
                        r.mx = mine.mx;
                        r.mkind = mine.mkind;
                        r.mpath = mine.mpath;
                        r.mname = mine.mname;
                        r.mmime = mine.mmime;
                        r.mw = mine.mw;
                        r.mh = mine.mh;
                        r.mid = mine.mid;
                        save();
                        final int slot = slotOf(q);
                        if (slot >= 0) deliver(slot, r, true);
                    } catch (Throwable t) {
                        FileLog.e(t);
                    } finally {
                        enter(account);
                    }
                }
            }, 150);
        }
    }

    private static void pushChat(int account, Chat c) {
        final TLRPC.TL_updates upd = chatUpdates(c, null, account);
        Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(account).processUpdates(upd, false));
    }

    private static TLObject chanSent(int account, Rec mine, long randomId) {
        final Chat c = chatById(-mine.peer);
        final TLRPC.TL_updates upd = new TLRPC.TL_updates();
        final TL_update.TL_updateMessageID uid = new TL_update.TL_updateMessageID();
        uid.id = mine.id;
        uid.random_id = randomId;
        upd.updates.add(uid);
        final TL_update.TL_updateNewChannelMessage un = new TL_update.TL_updateNewChannelMessage();
        un.message = build(mine, false);
        un.pts = c == null ? 1 : ++c.pts;
        un.pts_count = 1;
        if (c != null) {
            saveChats();
            upd.chats.add(channelOf(c));
            crossChat(account, mine, c);
            discussionCopy(account, mine, c);
        }
        upd.updates.add(un);
        addUsers(upd.users, account);
        upd.date = now();
        upd.seq = 0;
        return upd;
    }

    private static TLObject chatFull(int account, Chat c) {
        final TLRPC.TL_messages_chatFull r = new TLRPC.TL_messages_chatFull();
        final TLRPC.TL_channelFull f = new TLRPC.TL_channelFull();
        f.id = c.id;
        f.about = c.about == null ? "" : c.about;
        f.participants_count = 1 + c.members.size();
        f.admins_count = 1 + c.admins.size();
        f.flags |= 1 | 2;
        if (sees(c,selfId())) {
            long viewer=selfId();
            f.stories=inStories(-c.id,()->myPeerStories(viewer));
            f.flags2|=16;
        }
        f.participants_hidden = world().getBoolean("hiddenMembers:"+c.id,false);
        f.can_view_participants = !f.participants_hidden || isAdmin(c,selfId());
        if (isAdmin(c,selfId())) {
            JSONObject pending=data("requests:"+c.id);
            f.requests_pending=pending.length();
            if (f.requests_pending>0) f.flags|=1<<28;
            for (java.util.Iterator<String> it=pending.keys();it.hasNext() && f.recent_requesters.size()<3;) f.recent_requesters.add(Long.parseLong(it.next()));
        }
        for (String id:pins(c.id)) f.pinned_msg_id=Math.max(f.pinned_msg_id,Integer.parseInt(id));
        if (f.pinned_msg_id!=0) f.flags|=32;
        f.view_forum_as_messages = prefs().getBoolean("flat:" + c.id, false);
        f.linked_chat_id = linked(c.id);
        if (f.linked_chat_id != 0) f.flags |= 1 << 14;
        f.slowmode_seconds = world().getInt("slow:" + c.id, 0);
        if (f.slowmode_seconds > 0) f.flags |= 1 << 17;
        f.can_set_username = c.owner == selfId();
        f.bot_verification = verOf(-c.id);
        if (f.bot_verification != null) f.flags2 |= (1 << 17);
        f.can_delete_channel = c.owner == selfId();
        if (c.broadcast) {
            f.stargifts_available = true;
            f.stargifts_count = chatGiftCount(-c.id);
            f.flags2 |= (1 << 18);
        }
        final Rec last = lastOf(-c.id);
        f.read_inbox_max_id = last == null ? 0 : last.id;
        f.read_outbox_max_id = f.read_inbox_max_id;
        final TLRPC.Photo ph = avatarPhoto(-c.id);
        f.chat_photo = ph != null ? ph : new TLRPC.TL_photoEmpty();
        f.notify_settings = new TLRPC.TL_peerNotifySettings();
        f.pts = c.pts;
        r.full_chat = f;
        r.chats.add(channelOf(c));
        addUsers(r.users, account);
        return r;
    }

    private static TLRPC.ChannelParticipant participantOf(Chat c, long uid) {
        final TLRPC.ChannelParticipant p;
        if (uid == c.owner) {
            final TLRPC.TL_channelParticipantCreator cr = new TLRPC.TL_channelParticipantCreator();
            cr.admin_rights = fullRights();
            p = cr;
        } else if (c.admins.contains(uid)) {
            final TLRPC.TL_channelParticipantAdmin ad = new TLRPC.TL_channelParticipantAdmin();
            ad.admin_rights = rightsFor(c, uid);
            ad.promoted_by = c.owner;
            ad.can_edit = c.owner == selfId();
            ad.flags |= 1;
            p = ad;
        } else {
            p = new TLRPC.TL_channelParticipant();
        }
        p.user_id = uid;
        p.peer = peer(uid);
        p.date = c.date;
        return p;
    }

    private static TLObject participants(int account, Chat c, TLRPC.TL_channels_getParticipants q) {
        TLRPC.TL_channels_channelParticipants r=new TLRPC.TL_channels_channelParticipants();
        TLRPC.ChannelParticipantsFilter filter=q.filter;
        boolean kicked=filter instanceof TLRPC.TL_channelParticipantsKicked;
        boolean banned=filter instanceof TLRPC.TL_channelParticipantsBanned;
        if ((kicked || banned) && !isAdmin(c,selfId())) throw failure("CHAT_ADMIN_REQUIRED");
        java.util.LinkedHashSet<Long> candidates=new java.util.LinkedHashSet<>();
        candidates.add(c.owner); candidates.addAll(c.admins); candidates.addAll(c.members);
        if (kicked) candidates.addAll(allProfiles());
        for (long uid:candidates) {
            if (world().getBoolean("hiddenMembers:"+c.id,false) && !isAdmin(c,selfId()) && !isAdmin(c,uid) && uid!=selfId()) continue;
            if (filter instanceof TLRPC.TL_channelParticipantsAdmins && !isAdmin(c,uid)) continue;
            TLRPC.User user=userOf(uid);
            if (filter instanceof TLRPC.TL_channelParticipantsBots && (user==null || !user.bot)) continue;
            if (filter!=null && filter.q!=null && !filter.q.isEmpty()) {
                String label=user==null?plabel(uid):user.first_name+" "+user.last_name+" "+user.username;
                if (!label.toLowerCase().contains(filter.q.toLowerCase())) continue;
            }
            TLRPC.ChannelParticipant p;
            if (kicked || banned) {
                TLRPC.TL_chatBannedRights rights=restrictions(c.id,uid);
                if (rights.flags==0 || rights.view_messages!=kicked) continue;
                p=new TLRPC.TL_channelParticipantBanned();
                p.user_id=uid; p.peer=peer(uid); p.kicked_by=c.owner; p.date=c.date; p.banned_rights=rights; p.left=kicked;
            } else p=participantOf(c,uid);
            if (r.count++<q.offset || q.limit>0 && r.participants.size()>=q.limit) continue;
            r.participants.add(p);
        }
        r.chats.add(channelOf(c)); addUsers(r.users,account);
        return r;
    }

    private static boolean chatHandlers = true;

    private static Chat chatByHash(String h) {
        if (h == null) return null;
        h = h.replace("+", "");
        if (!h.startsWith("bgc")) return null;
        try {
            return chatById(Long.parseLong(h.substring(3)));
        } catch (Exception e) {
            return null;
        }
    }

    private static void joinChat(Chat c) {
        if (sees(c, selfId())) return;
        requestEntry(c);
        c.members.add(selfId());
        chats.add(c);
        putGlobal(c);
        final Rec jr = add(-c.id, false, c.title);
        jr.mkind = "chcreate";
        jr.from = c.owner;
        save();
    }

    private static TLObject answerChat(int account, TLObject req) {
        if (req instanceof TLRPC.TL_messages_exportChatInvite) {
            final long pid = toId(((TLRPC.TL_messages_exportChatInvite) req).peer);
            Chat inviteChat=memberChat(-pid,false);
            if (!isAdmin(inviteChat,selfId()) && (inviteChat.broadcast || restrictions(inviteChat.id,0).invite_users)) throw failure("CHAT_ADMIN_REQUIRED");
            final TLRPC.TL_chatInviteExported e = new TLRPC.TL_chatInviteExported();
            e.permanent = true;
            e.link = "https://t.me/+bgc" + (-pid);
            e.admin_id = selfId();
            e.date = now();
            return e;
        }
        if (req instanceof TLRPC.TL_messages_checkChatInvite) {
            final Chat c = chatByHash(((TLRPC.TL_messages_checkChatInvite) req).hash);
            if (c == null) throw new IllegalStateException("ERR:INVITE_HASH_INVALID");
            if (sees(c, selfId())) {
                final TLRPC.TL_chatInviteAlready r = new TLRPC.TL_chatInviteAlready();
                r.chat = channelOf(c);
                return r;
            }
            final TLRPC.TL_chatInvite r = new TLRPC.TL_chatInvite();
            r.title = c.title;
            r.channel = true;
            r.request_needed = world().getBoolean("approval:"+c.id,false);
            r.broadcast = c.broadcast;
            r.megagroup = !c.broadcast;
            r.flags |= 1 | (c.broadcast ? 2 : 8);
            r.photo = new TLRPC.TL_photoEmpty();
            r.participants_count = 1 + c.members.size();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_importChatInvite) {
            final Chat c = chatByHash(((TLRPC.TL_messages_importChatInvite) req).hash);
            if (c == null) throw new IllegalStateException("ERR:INVITE_HASH_INVALID");
            joinChat(c);
            final TLRPC.TL_chatInviteJoinResultOk r = new TLRPC.TL_chatInviteJoinResultOk();
            r.updates = chatUpdates(c, null, account);
            return r;
        }
        if (req instanceof TLRPC.TL_channels_getAdminedPublicChannels) {
            TLRPC.TL_messages_chats out=new TLRPC.TL_messages_chats();
            for (Chat c:chats) if (isAdmin(c,selfId()) && !c.username.isEmpty()) out.chats.add(channelOf(c));
            return out;
        }
        if (req instanceof TLRPC.TL_channels_createChannel) {
            final TLRPC.TL_channels_createChannel q = (TLRPC.TL_channels_createChannel) req;
            final Chat c = createChat(q.title, q.about, q.broadcast, null);
            if (q.forum && !q.broadcast) world().edit().putBoolean("forum:" + c.id, true).apply();
            return chatUpdates(c, createRec(c), account);
        }
        if (req instanceof TLRPC.TL_messages_createChat) {
            final TLRPC.TL_messages_createChat q = (TLRPC.TL_messages_createChat) req;
            final ArrayList<Long> mem = new ArrayList<>();
            for (TLRPC.InputUser iu : q.users) {
                if (iu instanceof TLRPC.TL_inputUser && iu.user_id != selfId()) mem.add(iu.user_id);
            }
            final Chat c = createChat(q.title, "", false, mem);
            for (long mm : mem) notifyMember(account, c, mm);
            final TLRPC.TL_messages_invitedUsers r = new TLRPC.TL_messages_invitedUsers();
            r.updates = chatUpdates(c, createRec(c), account);
            return r;
        }
        if (req instanceof TLRPC.TL_channels_getFullChannel) {
            final Chat c = chatById(channelIdOf(((TLRPC.TL_channels_getFullChannel) req).channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            return chatFull(account, c);
        }
        if (req instanceof TLRPC.TL_channels_getChannels) {
            final TLRPC.TL_messages_chats r = new TLRPC.TL_messages_chats();
            for (TLRPC.InputChannel ic : ((TLRPC.TL_channels_getChannels) req).id) {
                final Chat c = chatById(channelIdOf(ic));
                if (c != null) r.chats.add(channelOf(c));
            }
            return r;
        }
        if (req instanceof TLRPC.TL_channels_getParticipants) {
            final Chat c = chatById(channelIdOf(((TLRPC.TL_channels_getParticipants) req).channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            return participants(account,c,(TLRPC.TL_channels_getParticipants)req);
        }
        if (req instanceof TLRPC.TL_channels_getParticipant) {
            final TLRPC.TL_channels_getParticipant q = (TLRPC.TL_channels_getParticipant) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            final TLRPC.TL_channels_channelParticipant r = new TLRPC.TL_channels_channelParticipant();
            final long uid = toId(q.participant);
            if (!sees(c, uid)) throw new IllegalStateException("ERR:USER_NOT_PARTICIPANT");
            r.participant = participantOf(c, uid);
            r.chats.add(channelOf(c));
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TLRPC.TL_channels_editTitle) {
            final TLRPC.TL_channels_editTitle q = (TLRPC.TL_channels_editTitle) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null || !isAdmin(c,selfId()) || !rightsFor(c,selfId()).change_info) throw failure("CHAT_ADMIN_REQUIRED");
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            c.title = q.title;
            saveChats();
            return chatUpdates(c, null, account);
        }
        if (req instanceof TLRPC.TL_messages_editChatAbout) {
            final TLRPC.TL_messages_editChatAbout q = (TLRPC.TL_messages_editChatAbout) req;
            final Chat c = chatById(q.peer instanceof TLRPC.TL_inputPeerChannel ? q.peer.channel_id : 0);
            if (c == null || !isAdmin(c,selfId()) || !rightsFor(c,selfId()).change_info) throw failure("CHAT_ADMIN_REQUIRED");
            if (c != null) {
                c.about = q.about == null ? "" : q.about;
                saveChats();
            }
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_channels_updateUsername) {
            final TLRPC.TL_channels_updateUsername q = (TLRPC.TL_channels_updateUsername) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null || !isAdmin(c,selfId()) || !rightsFor(c,selfId()).change_info) throw failure("CHAT_ADMIN_REQUIRED");
            if (c != null) {
                Chat duplicate=chatByUsername(q.username);
                if (duplicate!=null && duplicate.id!=c.id) throw failure("USERNAME_OCCUPIED");
                c.username = q.username == null ? "" : q.username;
                saveChats();
                pushChat(account, c);
            }
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_channels_editPhoto) {
            final TLRPC.TL_channels_editPhoto q = (TLRPC.TL_channels_editPhoto) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null || !isAdmin(c,selfId()) || !rightsFor(c,selfId()).change_info) throw failure("CHAT_ADMIN_REQUIRED");
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            if (q.photo instanceof TLRPC.TL_inputChatUploadedPhoto && ((TLRPC.TL_inputChatUploadedPhoto) q.photo).file != null) {
                final TLRPC.InputFile f = ((TLRPC.TL_inputChatUploadedPhoto) q.photo).file;
                final File got = assemble(f.id, Math.max(1, f.parts), "chat.jpg");
                if (got != null && got.exists()) {
                    setAvatar(account, -c.id, got);
                }
            } else {
                clearAvatar(account, -c.id);
            }
            return chatUpdates(c, null, account);
        }
        if (req instanceof TLRPC.TL_channels_inviteToChannel) {
            final TLRPC.TL_channels_inviteToChannel q = (TLRPC.TL_channels_inviteToChannel) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            if (!sees(c,selfId()) || !isAdmin(c,selfId()) && (c.broadcast || restrictions(c.id,0).invite_users || restrictions(c.id,selfId()).invite_users)) throw failure("CHAT_ADMIN_REQUIRED");
            for (TLRPC.InputUser iu : q.users) {
                if (iu instanceof TLRPC.TL_inputUser && iu.user_id != selfId() && iu.user_id != c.owner && !c.members.contains(iu.user_id)) {
                    if (restrictions(c.id,iu.user_id).view_messages) throw failure("USER_BANNED_IN_CHANNEL");
                    c.members.add(iu.user_id);
                }
            }
            saveChats();
            for (long mm : c.members) notifyMember(account, c, mm);
            final TLRPC.TL_messages_invitedUsers r = new TLRPC.TL_messages_invitedUsers();
            r.updates = chatUpdates(c, null, account);
            return r;
        }
        if (req instanceof TLRPC.TL_channels_editAdmin) {
            final TLRPC.TL_channels_editAdmin q = (TLRPC.TL_channels_editAdmin) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            if (c.owner != selfId()) throw new IllegalStateException("ERR:CHAT_ADMIN_REQUIRED");
            final long uid = q.user_id instanceof TLRPC.TL_inputUser ? q.user_id.user_id : 0;
            if (uid == 0 || uid == c.owner) throw new IllegalStateException("ERR:USER_ID_INVALID");
            final TLRPC.TL_chatAdminRights ar = q.admin_rights;
            final boolean on = ar != null && (ar.change_info || ar.post_messages || ar.edit_messages || ar.delete_messages || ar.ban_users || ar.invite_users || ar.pin_messages || ar.add_admins || ar.manage_call || ar.anonymous || ar.manage_topics || ar.post_stories || ar.edit_stories || ar.delete_stories || ar.other);
            world().edit().putString("admin:"+c.id+":"+uid,on?packTL(ar):"").apply();
            if (on) {
                if (!c.members.contains(uid)) c.members.add(uid);
                if (!c.admins.contains(uid)) c.admins.add(uid);
            } else {
                c.admins.remove(Long.valueOf(uid));
            }
            saveChats();
            putGlobal(c);
            pushTo(account, c, uid);
            return chatUpdates(c, null, account);
        }
        if (req instanceof TLRPC.TL_channels_editBanned) {
            final TLRPC.TL_channels_editBanned q = (TLRPC.TL_channels_editBanned) req;
            final Chat c = chatById(channelIdOf(q.channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            if (!isAdmin(c,selfId()) || !rightsFor(c,selfId()).ban_users) throw failure("CHAT_ADMIN_REQUIRED");
            final long uid = toId(q.participant);
            if (uid <= 0 || uid == c.owner || (isAdmin(c,uid) && c.owner != selfId())) throw failure("USER_ADMIN_INVALID");
            world().edit().putString("ban:" + c.id + ":" + uid, packTL(q.banned_rights)).apply();
            if (q.banned_rights != null && q.banned_rights.view_messages) {
                c.members.remove(Long.valueOf(uid));
                c.admins.remove(Long.valueOf(uid));
                putGlobal(c);
            }
            return chatUpdates(c, null, account);
        }
        if (req instanceof TLRPC.TL_channels_joinChannel) {
            Chat c = chatById(channelIdOf(((TLRPC.TL_channels_joinChannel) req).channel));
            if (c == null) throw new IllegalStateException("ERR:CHANNEL_INVALID");
            joinChat(c);
            TLRPC.TL_chatInviteJoinResultOk result=new TLRPC.TL_chatInviteJoinResultOk();
            result.updates=chatUpdates(c,null,account);
            return result;
        }
        if (req instanceof TLRPC.TL_channels_leaveChannel || req instanceof TLRPC.TL_channels_deleteChannel) {
            final long cid = channelIdOf(req instanceof TLRPC.TL_channels_leaveChannel ? ((TLRPC.TL_channels_leaveChannel) req).channel : ((TLRPC.TL_channels_deleteChannel) req).channel);
            final Chat c = chatById(cid);
            if (c != null) {
                if (req instanceof TLRPC.TL_channels_deleteChannel && c.owner!=selfId()) throw failure("CHAT_ADMIN_REQUIRED");
                if (!sees(c,selfId())) throw failure("USER_NOT_PARTICIPANT");
                chats.remove(c);
                saveChats(false);
                if (req instanceof TLRPC.TL_channels_leaveChannel) {
                    c.members.remove(Long.valueOf(selfId()));
                    c.admins.remove(Long.valueOf(selfId()));
                    if (c.owner == selfId() && !c.members.isEmpty()) c.owner = c.members.remove(0);
                    if (c.owner != selfId() && !(c.members.isEmpty() && c.owner == 0)) putGlobal(c);
                }
                records.removeIf(x -> x.peer == -cid);
                save();
            }
            final TLRPC.TL_updates upd = new TLRPC.TL_updates();
            upd.date = now();
            return upd;
        }
        if (req instanceof TLRPC.TL_updates_getChannelDifference) {
            final Chat c = chatById(channelIdOf(((TLRPC.TL_updates_getChannelDifference) req).channel));
            final TLRPC.TL_updates_channelDifferenceEmpty r = new TLRPC.TL_updates_channelDifferenceEmpty();
            r.isFinal = true;
            r.pts = c == null ? 1 : c.pts;
            r.flags |= 1;
            return r;
        }
        if (req instanceof TLRPC.TL_channels_readHistory) {
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_channels_getMessages) {
            final TLRPC.TL_channels_getMessages q = (TLRPC.TL_channels_getMessages) req;
            final long cid = channelIdOf(q.channel);
            final TLRPC.TL_messages_channelMessages r = new TLRPC.TL_messages_channelMessages();
            for (int mid : q.id) {
                for (Rec x : records) {
                    if (x.peer == -cid && x.id == mid) r.messages.add(build(x, false));
                }
            }
            final Chat c = chatById(cid);
            if (c != null) {
                r.chats.add(channelOf(c));
                r.pts = c.pts;
            }
            r.count = r.messages.size();
            addUsers(r.users, account);
            return r;
        }
        return null;
    }

    // ---------------------------------------------------------------- avatars

    private static SharedPreferences avaPrefs(long uid) {
        return isProfile(uid) ? prefsOf(uid) : world();
    }

    private static String lastStatusLog = "";

    private static TLRPC.EmojiStatus emojiStatusOf() {
        return emojiStatusOf(prefs());
    }

    private static TLRPC.EmojiStatus emojiStatusOf(android.content.SharedPreferences sp) {
        final String js = sp.getString("emoji_status", "");
        if (js.isEmpty()) return null;
        try {
            final JSONObject o = new JSONObject(js);
            if ("col".equals(o.optString("k"))) {
                final TLRPC.TL_emojiStatusCollectible c = new TLRPC.TL_emojiStatusCollectible();
                c.collectible_id = o.optLong("cid");
                c.document_id = o.optLong("doc");
                c.title = o.optString("title", "");
                c.slug = o.optString("slug", "");
                long pd0 = o.optLong("pdoc");
                if (pd0 != 0) pd0 = patBase(pd0) + STATUS_PAT;
                c.pattern_document_id = pd0;
                c.center_color = o.optInt("c1");
                c.edge_color = o.optInt("c2");
                c.pattern_color = o.optInt("c3");
                c.text_color = o.optInt("c4");
                if (!js.equals(lastStatusLog)) {
                    lastStatusLog = js;
                    log("status collectible doc=" + c.document_id + " pdoc=" + pd0 + " center=" + Integer.toHexString(c.center_color)
                            + " edge=" + Integer.toHexString(c.edge_color) + " pattern=" + Integer.toHexString(c.pattern_color)
                            + " text=" + Integer.toHexString(c.text_color));
                }
                c.until = o.optInt("until");
                if (c.until != 0) c.flags |= 1;
                return c;
            }
            final TLRPC.TL_emojiStatus e = new TLRPC.TL_emojiStatus();
            e.document_id = o.optLong("doc");
            e.until = o.optInt("until");
            if (e.until != 0) e.flags |= 1;
            return e;
        } catch (Exception e) {
            return null;
        }
    }

    private static long avaId(long uid) {
        return avaPrefs(uid).getLong("ava_" + uid, 0);
    }

    private static File avaFile(long uid) {
        return new File(dir(), "ava_" + uid + ".jpg");
    }

    private static TLRPC.UserProfilePhoto profilePhotoOf(long uid) {
        final long pid = avaId(uid);
        if (pid == 0 || !avaFile(uid).exists()) {
            return null;
        }
        final TLRPC.TL_userProfilePhoto up = new TLRPC.TL_userProfilePhoto();
        up.photo_id = pid;
        up.dc_id = 2;
        up.photo_small = new TLRPC.TL_fileLocationToBeDeprecated();
        up.photo_small.volume_id = -pid;
        up.photo_small.local_id = 'a';
        up.photo_big = new TLRPC.TL_fileLocationToBeDeprecated();
        up.photo_big.volume_id = -pid;
        up.photo_big.local_id = 'c';
        return up;
    }

    private static TLRPC.TL_photo avatarPhoto(long uid) {
        final long pid = avaId(uid);
        if (pid == 0 || !avaFile(uid).exists()) {
            return null;
        }
        final android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(avaFile(uid).getAbsolutePath(), o);
        final TLRPC.TL_photo p = new TLRPC.TL_photo();
        p.id = pid;
        p.access_hash = 1;
        p.file_reference = new byte[0];
        p.date = now();
        p.dc_id = 2;
        final TLRPC.TL_photoSize ps = new TLRPC.TL_photoSize();
        ps.type = "x";
        ps.w = Math.max(1, o.outWidth);
        ps.h = Math.max(1, o.outHeight);
        ps.size = (int) avaFile(uid).length();
        ps.location = new TLRPC.TL_fileLocationToBeDeprecated();
        ps.location.volume_id = -pid;
        ps.location.local_id = 'c';
        p.sizes.add(ps);
        return p;
    }

    private static android.graphics.Bitmap scaled(android.graphics.Bitmap b, int max) {
        final float k = Math.min(1f, max / (float) Math.max(b.getWidth(), b.getHeight()));
        if (k >= 1f) return b;
        return android.graphics.Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
    }

    private static void writeJpeg(android.graphics.Bitmap b, File f) throws java.io.IOException {
        try (FileOutputStream os = new FileOutputStream(f)) {
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, os);
        }
    }

    /** Stores an image as the avatar of the user and drops it into the client's file cache. */
    private static boolean setAvatar(int account, long uid, File src) {
        try {
            final android.graphics.Bitmap full = android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath());
            if (full == null) {
                log("avatar: cannot decode " + src.getName());
                return false;
            }
            final long pid = 9100000000000L + (random.nextLong() & 0xffffffffL);
            final File big = avaFile(uid);
            writeJpeg(scaled(full, 800), big);
            final File small = new File(dir(), "ava_" + uid + "_s.jpg");
            writeJpeg(scaled(full, 160), small);
            avaPrefs(uid).edit().putLong("ava_" + uid, pid).apply();
            final TLRPC.TL_fileLocationToBeDeprecated lb = new TLRPC.TL_fileLocationToBeDeprecated();
            lb.volume_id = -pid;
            lb.local_id = 'c';
            final TLRPC.TL_fileLocationToBeDeprecated ls = new TLRPC.TL_fileLocationToBeDeprecated();
            ls.volume_id = -pid;
            ls.local_id = 'a';
            copyFile(big, FileLoader.getInstance(account).getPathToAttach(lb, true));
            copyFile(big, FileLoader.getInstance(account).getPathToAttach(lb, false));
            copyFile(small, FileLoader.getInstance(account).getPathToAttach(ls, true));
            copyFile(small, FileLoader.getInstance(account).getPathToAttach(ls, false));
            final TLRPC.TL_photoSize ps = new TLRPC.TL_photoSize();
            ps.type = "x";
            ps.location = lb;
            copyFile(big, FileLoader.getInstance(account).getPathToAttach(ps, true));
            log("avatar set for " + uid);
            pushUser(account, uid);
            return true;
        } catch (Throwable t) {
            log("avatar failed: " + t);
            FileLog.e(t);
            return false;
        }
    }

    private static void clearAvatar(int account, long uid) {
        avaPrefs(uid).edit().remove("ava_" + uid).apply();
        avaFile(uid).delete();
        pushUser(account, uid);
    }

    private static void pushUser(int account, long uid) {
        if (uid < 0) {
            final Chat c = chatById(-uid);
            if (c != null) pushChat(account, c);
            return;
        }
        final TLRPC.User u;
        if (uid == selfId()) {
            applySelf(account);
            u = self(account);
        } else {
            u = userOf(uid);
        }
        if (u == null) return;
        MessagesStorage.getInstance(account).putUsersAndChats(java.util.Collections.singletonList(u), null, true, true);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController.getInstance(account).putUser(u, false);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR | MessagesController.UPDATE_MASK_NAME);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged);
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    private static long inputUserId(TLRPC.InputUser iu) {
        if (iu instanceof TLRPC.TL_inputUserSelf) return selfId();
        if (iu != null) return iu.user_id;
        return selfId();
    }

    // ---------------------------------------------------------------- wallet

    private static void setStars(int account, long v) {
        prefs().edit().putLong("stars", Math.max(0, v)).apply();
        walletRefresh(account);
    }

    private static void setGram(int account, long nano) {
        prefs().edit().putLong("gram", Math.max(0, nano)).apply();
        walletRefresh(account);
    }

    private static void walletRefresh(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                StarsController.getInstance(account).updateBalance(TL_stars.StarsAmount.ofStars(prefs().getLong("stars", 100000L)));
                StarsController.getInstance(account).invalidateTransactions(true);
                final TL_stars.TL_starsTonAmount t = new TL_stars.TL_starsTonAmount();
                t.amount = prefs().getLong("gram", 5000000000L);
                StarsController.getTonInstance(account).updateBalance(t);
                StarsController.getTonInstance(account).invalidateTransactions(true);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void txTo(SharedPreferences sp, long amount, boolean ton, String title, long peerId) {
        try {
            final JSONArray arr = new JSONArray(sp.getString("txs", "[]"));
            final JSONObject o = new JSONObject();
            o.put("id", Long.toHexString(random.nextLong() & 0xffffffffffffL));
            o.put("date", now());
            o.put("amount", amount);
            o.put("ton", ton);
            o.put("title", title == null ? "" : title);
            o.put("desc", "");
            o.put("peer", peerId);
            final JSONArray out = new JSONArray();
            out.put(o);
            for (int i = 0; i < arr.length() && out.length() < 200; i++) {
                out.put(arr.get(i));
            }
            sp.edit().putString("txs", out.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void tx(int account, long amount, boolean ton, String title, String desc, long peerId) {
        try {
            final JSONArray arr = new JSONArray(prefs().getString("txs", "[]"));
            final JSONObject o = new JSONObject();
            o.put("id", Long.toHexString(random.nextLong() & 0xffffffffffffL));
            o.put("date", now());
            o.put("amount", amount);
            o.put("ton", ton);
            o.put("title", title == null ? "" : title);
            o.put("desc", desc == null ? "" : desc);
            o.put("peer", peerId);
            final JSONArray out = new JSONArray();
            out.put(o);
            for (int i = 0; i < arr.length() && out.length() < 200; i++) {
                out.put(arr.get(i));
            }
            prefs().edit().putString("txs", out.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static TL_stars.TL_payments_starsStatus statusOf(int account, boolean ton, boolean history) {
        final TL_stars.TL_payments_starsStatus r = new TL_stars.TL_payments_starsStatus();
        if (ton) {
            final TL_stars.TL_starsTonAmount t = new TL_stars.TL_starsTonAmount();
            t.amount = prefs().getLong("gram", 5000000000L);
            r.balance = t;
        } else {
            r.balance = TL_stars.StarsAmount.ofStars(prefs().getLong("stars", 100000L));
        }
        if (history) {
            try {
                final JSONArray arr = new JSONArray(prefs().getString("txs", "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    final JSONObject o = arr.getJSONObject(i);
                    if (o.optBoolean("ton", false) != ton) continue;
                    final TL_stars.TL_starsTransaction t = new TL_stars.TL_starsTransaction();
                    t.id = o.getString("id");
                    t.date = o.getInt("date");
                    final long a = o.getLong("amount");
                    if (ton) {
                        final TL_stars.TL_starsTonAmount ta = new TL_stars.TL_starsTonAmount();
                        ta.amount = a;
                        t.amount = ta;
                    } else {
                        t.amount = TL_stars.StarsAmount.ofStars(a);
                    }
                    t.title = o.optString("title", "");
                    t.flags |= 1 << 0;
                    final String desc = o.optString("desc", "");
                    if (!desc.isEmpty()) {
                        t.description = desc;
                        t.flags |= 2;
                    }
                    final long pid = o.optLong("peer", 0);
                    final TL_stars.TL_starsTransactionPeer tp = new TL_stars.TL_starsTransactionPeer();
                    tp.peer = peer(pid == 0 ? BOT_ID : pid);
                    t.peer = tp;
                    r.history.add(t);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            r.flags |= 8;
        }
        addUsers(r.users, account);
        return r;
    }

    private static void addMyGift(int account, Def d, boolean unique, boolean pinned) {
        addMyGift(account, d, unique, pinned, 0);
    }

    private static MyGift addMyGift(int account, Def d, boolean unique, boolean pinned, long from) {
        return addMyGift(account, d, unique, pinned, from, "", false);
    }

    private static int msgOf(MyGift m) {
        for (int i = records.size() - 1; i >= 0; i--) {
            final Rec r = records.get(i);
            if (r.mid == m.uid && (r.mkind.equals("sgift") || r.mkind.equals("ugift"))) {
                return r.id;
            }
        }
        return (int) (m.uid & 0x3fffffffL) + 1;
    }

    private static MyGift giftByMsg(int id) {
        for (Rec r : records) {
            if (r.id == id && (r.mkind.equals("sgift") || r.mkind.equals("ugift"))) {
                final MyGift m = myGiftByUid(r.mid);
                if (m != null) return m;
            }
        }
        for (MyGift m : myGifts) {
            if (msgOf(m) == id) return m;
        }
        return null;
    }

    private static MyGift giftByInput(TL_stars.InputSavedStarGift in) {
        if (in instanceof TL_stars.TL_inputSavedStarGiftUser) {
            return giftByMsg(((TL_stars.TL_inputSavedStarGiftUser) in).msg_id);
        }
        if (in instanceof TL_stars.TL_inputSavedStarGiftChat) {
            return myGiftByUid(((TL_stars.TL_inputSavedStarGiftChat) in).saved_id);
        }
        if (in instanceof TL_stars.TL_inputSavedStarGiftSlug) {
            final ArrayList<Found> sl = scanAll(((TL_stars.TL_inputSavedStarGiftSlug) in).slug, 0, false);
            return sl.isEmpty() ? null : sl.get(0).m;
        }
        return null;
    }

    private static MyGift addMyGift(int account, Def d, boolean unique, boolean pinned, long from, String comment, boolean hidden) {
        return addMyGift(account, d, unique, pinned, from, comment, hidden, 0L);
    }

    private static MyGift addMyGift(int account, Def d, boolean unique, boolean pinned, long from, String comment, boolean hidden, long forceUid) {
        final MyGift m = new MyGift();
        m.from = from == 0 ? selfId() : from;
        m.comment = comment == null ? "" : comment;
        m.hidden = hidden;
        m.uid = forceUid != 0 ? forceUid : 6000000000000L + (random.nextLong() & 0xffffffffL);
        m.def = d.id;
        m.num = Math.max(1, d.sold);
        m.unique = unique;
        m.pinned = false;
        if (unique) {
            d.upgraded++;
            m.num = d.upgraded;
            saveDefs();
        }
        m.date = now();
        m.bd = random.nextInt(BACKDROPS.length);
        myGifts.add(m);
        saveMyGifts();
        refreshGifts(account);
        giftMessage(account, from == 0 ? selfId() : from, from == 0, m, d);
        return m;
    }

    private static void refreshGifts(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                final StarsController sc = StarsController.getInstance(account);
                sc.invalidateProfileGifts(selfId());
                sc.invalidateProfileGifts(0);
                for (MyGift cg : myGifts) {
                    if (cg.chat != 0) sc.invalidateProfileGifts(cg.chat);
                }
                final TLRPC.UserFull uf = MessagesController.getInstance(account).getUserFull(selfId());
                if (uf != null) {
                    uf.stargifts_count = selfGiftCount();
                    uf.flags2 |= (1 << 18);
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.userInfoDidLoad, selfId(), uf);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    // ---------------------------------------------------------------- uploaded files

    private static File partsDir(long fileId) {
        final File d = new File(ApplicationLoader.applicationContext.getCacheDir(), "offline_up/" + fileId);
        d.mkdirs();
        return d;
    }

    private static void savePart(long fileId, int part, org.telegram.tgnet.NativeByteBuffer bytes) {
        if (bytes == null) {
            return;
        }
        try {
            final int pos = bytes.position();
            bytes.rewind();
            final byte[] data = new byte[bytes.limit()];
            bytes.readBytes(data, false);
            bytes.position(pos);
            try (FileOutputStream os = new FileOutputStream(new File(partsDir(fileId), "p" + part))) {
                os.write(data);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static File assemble(long fileId, int parts, String name) {
        try {
            final File out = new File(dir(), "up_" + fileId + "_" + name.replaceAll("[^A-Za-z0-9._-]", "_"));
            try (FileOutputStream os = new FileOutputStream(out)) {
                for (int i = 0; i < parts; i++) {
                    final File pf = new File(partsDir(fileId), "p" + i);
                    if (!pf.exists()) {
                        continue;
                    }
                    try (FileInputStream in = new FileInputStream(pf)) {
                        final byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                        }
                    }
                    pf.delete();
                }
            }
            return out;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    // ---------------------------------------------------------------- bot

    private static void applySelf(int account) {
        final TLRPC.TL_user u = self(account);
        UserConfig.getInstance(account).setCurrentUser(u);
        UserConfig.getInstance(account).saveConfig(true);
        final ArrayList<TLRPC.User> list = new ArrayList<>();
        list.add(u);
        MessagesStorage.getInstance(account).putUsersAndChats(list, null, true, true);
        AndroidUtilities.runOnUIThread(() -> {
            MessagesController.getInstance(account).putUser(u, false);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces,
                    MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_STATUS | MessagesController.UPDATE_MASK_EMOJI_STATUS);
        });
    }

    private static final String HELP =
            "Gift Studio — локальная песочница. Всё удобнее делать в мини-приложении (кнопка «Studio» или /studio). Команды:\n\n"
                    + "ПОДАРКИ\n"
                    + "/newgift Название | тираж | цена | эмодзи | издатель — новый подарок в магазин. Тираж 0 = без лимита, издатель: me, bot или пусто. Потом пришлите .tgs файлом или /skip\n"
                    + "/gifts — подарки в магазине\n"
                    + "/delgift Название — убрать из магазина\n"
                    + "/mint Название — выдать себе уникальный подарок (закрепится в профиле)\n"
                    + "/clear — убрать все свои подарки\n"
                    + "/stars N — баланс звёзд\n"
                    + "/wallet N — баланс кошелька Money в GRAM (например /wallet 12.5)\n\n"
                    + "ВЕРИФИКАЦИЯ\n"
                    + "/verify — синяя галочка вкл/выкл\n"
                    + "/newbadge Название | описание | эмодзи — своя верификация вроде Major или Hold. Потом пришлите .tgs/png иконкой или /skip\n"
                    + "/badge Название — показать в профиле, /badge off — убрать\n"
                    + "/badges — список, /delbadge Название\n\n"
                    + "ПРОФИЛЬ\n"
                    + "/name Имя | Фамилия, /username ник, /about текст\n"
                    + "/premium, /scam, /fake — метки вкл/выкл\n"
                    + "КОЛЛЕКЦИОННОЕ\n"
                    + "/collect username ник — коллекционный username (/collect username off ник — убрать)\n"
                    + "/collect number [цифры] — коллекционный номер +888…, /collect number off\n\n"
                    + "СЕРВИС\n"
                    + "/studio — ссылка на мини-приложение, /log — журнал ошибок, /system текст — сообщение от Telegram\n"
                    + "Имя, фамилию и описание можно менять и в обычных настройках профиля.";

    private static String pendingKind = "";
    private static Def pendingDef;
    private static Badge pendingBadge;

    private static void handleCommand(int account, String text) {
        if (text == null) {
            return;
        }
        final String t = text.trim();
        if (!t.startsWith("/")) {
            botSay(account, "Я понимаю только команды. Напиши /help");
            return;
        }
        final String[] parts = t.split("\\s+", 2);
        final String cmd = parts[0].toLowerCase();
        final String arg = parts.length > 1 ? parts[1].trim() : "";
        switch (cmd) {
            case "/start":
            case "/help":
                botSay(account, HELP);
                break;
            case "/studio":
                botSay(account, "Мини-приложение открывается кнопкой «Studio» слева от поля ввода. Если кнопки нет — переоткройте чат.");
                break;
            case "/log": {
                final StringBuilder sb = new StringBuilder("Журнал:\n");
                synchronized (ButterGramOffline.class) {
                    final int from = Math.max(0, LOGS.size() - 25);
                    for (int i = from; i < LOGS.size(); i++) {
                        sb.append(LOGS.get(i)).append('\n');
                    }
                    if (LOGS.isEmpty()) sb.append("(пусто)");
                }
                botSay(account, sb.toString());
                break;
            }
            case "/system":
                sysSay(account, arg.isEmpty() ? "Тестовое системное сообщение." : arg);
                break;
            case "/collect": {
                final String[] ca = arg.split("\\s+");
                final boolean off = ca.length > 1 && ca[1].equalsIgnoreCase("off");
                try {
                    final JSONObject o = new JSONObject();
                    if (ca[0].equalsIgnoreCase("username") && ca.length > 1) {
                        o.put("kind", "username");
                        o.put("value", off ? (ca.length > 2 ? ca[2] : "") : ca[1]);
                        o.put("remove", off);
                    } else if (ca[0].equalsIgnoreCase("number")) {
                        o.put("kind", "number");
                        o.put("value", !off && ca.length > 1 ? ca[1] : "");
                        o.put("remove", off);
                    } else {
                        botSay(account, "Использование: /collect username ник | /collect number [цифры]");
                        break;
                    }
                    api("POST", "/api/coll", "", o.toString().getBytes("UTF-8"));
                    botSay(account, "Готово. Загляните в профиль.");
                } catch (Exception e) {
                    botSay(account, "Ошибка: " + e);
                }
                break;
            }
            case "/verify":
            case "/premium":
            case "/scam":
            case "/fake": {
                final String key = cmd.substring(1);
                final boolean v = !prefs().getBoolean(key.equals("verify") ? "verified" : key, false);
                prefs().edit().putBoolean(key.equals("verify") ? "verified" : key, v).apply();
                final TLRPC.TL_user u = self(account);
                if (key.equals("verify")) {
                    u.verified = v;
                } else if (key.equals("premium")) {
                    u.premium = v;
                } else if (key.equals("scam")) {
                    u.scam = v;
                } else {
                    u.fake = v;
                }
                applySelf(account);
                botSay(account, key + (v ? ": включено" : ": выключено"));
                break;
            }
            case "/name": {
                if (arg.isEmpty()) {
                    botSay(account, "Использование: /name Имя | Фамилия");
                    break;
                }
                final String[] nn = arg.split("\\|", 2);
                prefs().edit().putString("name", nn[0].trim()).putString("lastname", nn.length > 1 ? nn[1].trim() : "").apply();
                final TLRPC.TL_user u = self(account);
                u.first_name = nn[0].trim();
                u.last_name = nn.length > 1 && !nn[1].trim().isEmpty() ? nn[1].trim() : null;
                applySelf(account);
                botSay(account, "Имя изменено");
                break;
            }
            case "/username": {
                final String un = arg.replace("@", "").trim();
                prefs().edit().putString("username", un).apply();
                self(account).username = un.isEmpty() ? null : un;
                applySelf(account);
                botSay(account, un.isEmpty() ? "Username убран" : "Username: @" + un);
                break;
            }
            case "/about":
                prefs().edit().putString("about", arg).apply();
                botSay(account, "Описание обновлено");
                break;
            case "/wallet": {
                try {
                    final java.math.BigDecimal v = new java.math.BigDecimal(arg.trim().replace(',', '.'));
                    final long nano = v.multiply(new java.math.BigDecimal(1000000000L)).longValue();
                    prefs().edit().putLong("wbal", Math.max(0, nano)).apply();
                    wtxAdd(prefs(), true, Math.max(0, nano), 0, "EQ" + walletB64("bg-studio", 46), "Gift Studio");
                    walletPush(account);
                    botSay(account, "Баланс кошелька: " + v.toPlainString() + " GRAM (откройте Money заново, чтобы он обновился)");
                } catch (Exception e) {
                    botSay(account, "Использование: /wallet 12.5");
                }
                break;
            }
            case "/stars": {
                try {
                    setStars(account, Long.parseLong(arg.replaceAll("[^0-9]", "")));
                    botSay(account, "Баланс: " + prefs().getLong("stars", 0) + " ⭐ (откройте раздел звёзд заново, чтобы он обновился)");
                } catch (Exception e) {
                    botSay(account, "Использование: /stars 5000");
                }
                break;
            }
            case "/newgift": {
                final String[] a = arg.split("\\|");
                if (a.length < 3) {
                    botSay(account, "Использование: /newgift Название | тираж | цена | эмодзи | издатель\nПример: /newgift Hold Bear | 1000 | 250 | 🐻 | me");
                    break;
                }
                try {
                    final Def d = new Def();
                    d.id = 7200000000L + world().getInt("def_counter", 0);
                    world().edit().putInt("def_counter", world().getInt("def_counter", 0) + 1).apply();
                    d.title = a[0].trim();
                    d.supply = Integer.parseInt(a[1].trim());
                    d.price = Long.parseLong(a[2].trim());
                    if (a.length > 3 && !a[3].trim().isEmpty()) {
                        d.glyph = a[3].trim();
                    }
                    if (a.length > 4) {
                        d.issuer = a[4].trim().toLowerCase();
                    }
                    pendingKind = "gift";
                    pendingDef = d;
                    botSay(account, "Подарок «" + d.title + "» почти готов. Пришлите .tgs файлом (как документ), чтобы у него была анимация, или напишите /skip, чтобы использовать эмодзи " + d.glyph);
                } catch (Exception e) {
                    botSay(account, "Тираж и цена должны быть числами. Пример: /newgift Hold Bear | 1000 | 250 | 🐻 | me");
                }
                break;
            }
            case "/skip": {
                if (pendingKind.equals("gift") && pendingDef != null) {
                    finishGift(account, "");
                } else if (pendingKind.equals("badge") && pendingBadge != null) {
                    finishBadge(account, "");
                } else {
                    botSay(account, "Пропускать нечего");
                }
                break;
            }
            case "/gifts": {
                final StringBuilder sb = new StringBuilder("Магазин подарков:");
                for (Def d : defs) {
                    sb.append("\n").append(d.glyph).append(" ").append(d.title).append(" — ").append(d.price).append(" ⭐");
                    if (d.supply > 0) {
                        sb.append(", ").append(d.sold).append("/").append(d.supply);
                    }
                }
                sb.append("\n\nКупить можно в обычном окне подарков. /mint Название — выдать уникальный.");
                botSay(account, sb.toString());
                break;
            }
            case "/delgift": {
                final Def d = defByName(arg);
                if (d == null) {
                    botSay(account, "Такого подарка нет");
                } else {
                    defs.remove(d);
                    saveDefs();
                    botSay(account, "Подарок «" + d.title + "» убран из магазина");
                }
                break;
            }
            case "/gift":
            case "/mint": {
                Def d = defByName(arg);
                if (d == null) {
                    d = defs.isEmpty() ? null : defs.get(random.nextInt(defs.size()));
                }
                if (d == null) {
                    botSay(account, "В магазине пока пусто. /newgift");
                    break;
                }
                d.sold++;
                saveDefs();
                addMyGift(account, d, true, true);
                botSay(account, "Выдан уникальный подарок " + d.glyph + " " + d.title + " #" + d.sold + ". Закреплён в профиле.");
                break;
            }
            case "/clear":
                myGifts.clear();
                saveMyGifts();
                refreshGifts(account);
                botSay(account, "Подарки удалены");
                break;
            case "/newbadge": {
                final String[] a = arg.split("\\|");
                if (a[0].trim().isEmpty()) {
                    botSay(account, "Использование: /newbadge Название | описание | эмодзи\nПример: /newbadge Major | Подтверждено Major | 🔥");
                    break;
                }
                final Badge b = new Badge();
                b.id = 7300000000L + world().getInt("badge_counter", 0);
                world().edit().putInt("badge_counter", world().getInt("badge_counter", 0) + 1).apply();
                b.title = a[0].trim();
                b.desc = a.length > 1 ? a[1].trim() : b.title;
                if (a.length > 2 && !a[2].trim().isEmpty()) {
                    b.glyph = a[2].trim();
                }
                pendingKind = "badge";
                pendingBadge = b;
                botSay(account, "Верификация «" + b.title + "». Пришлите иконку файлом (.tgs или .png) или напишите /skip, чтобы использовать эмодзи " + b.glyph);
                break;
            }
            case "/badges": {
                final StringBuilder sb = new StringBuilder("Верификации:");
                for (Badge b : badges) {
                    sb.append("\n").append(b.glyph).append(" ").append(b.title).append(" — ").append(b.desc);
                }
                if (badges.isEmpty()) {
                    sb.append("\nпока нет. /newbadge");
                }
                botSay(account, sb.toString());
                break;
            }
            case "/badge": {
                if (arg.equalsIgnoreCase("off") || arg.isEmpty()) {
                    prefs().edit().putLong("badge", 0).apply();
                    self(account).bot_verification_icon = 0;
                    applySelf(account);
                    botSay(account, "Верификация убрана");
                    break;
                }
                final Badge b = badgeByName(arg);
                if (b == null) {
                    botSay(account, "Такой верификации нет. /badges");
                    break;
                }
                prefs().edit().putLong("badge", b.id).apply();
                self(account).bot_verification_icon = b.id;
                applySelf(account);
                botSay(account, "Верификация «" + b.title + "» показана в профиле");
                break;
            }
            case "/delbadge": {
                final Badge b = badgeByName(arg);
                if (b == null) {
                    botSay(account, "Такой верификации нет");
                } else {
                    badges.remove(b);
                    saveBadges();
                    if (prefs().getLong("badge", 0) == b.id) {
                        prefs().edit().putLong("badge", 0).apply();
                        self(account).bot_verification_icon = 0;
                        applySelf(account);
                    }
                    botSay(account, "Верификация «" + b.title + "» удалена");
                }
                break;
            }
            default:
                botSay(account, "Неизвестная команда. /help");
        }
    }

    private static void finishGift(int account, String file) {
        final Def d = pendingDef;
        pendingKind = "";
        pendingDef = null;
        if (d == null) {
            return;
        }
        d.file = file;
        defs.add(d);
        saveDefs();
        botSay(account, "Подарок " + d.glyph + " «" + d.title + "» добавлен в магазин: " + d.price + " ⭐"
                + (d.supply > 0 ? ", тираж " + d.supply : ", без лимита") + (file.isEmpty() ? "" : ", с анимацией")
                + ". Откройте окно подарков заново, чтобы он появился в списке.");
    }

    private static void finishBadge(int account, String file) {
        final Badge b = pendingBadge;
        pendingKind = "";
        pendingBadge = null;
        if (b == null) {
            return;
        }
        b.file = file;
        badges.add(b);
        saveBadges();
        botSay(account, "Верификация «" + b.title + "» создана. /badge " + b.title + " — показать в профиле.");
    }

    private static void handleFile(int account, File f, String name) {
        final String lower = name == null ? "" : name.toLowerCase();
        final boolean ok = lower.endsWith(".tgs") || lower.endsWith(".png") || lower.endsWith(".webp");
        if (pendingKind.equals("gift") && pendingDef != null) {
            if (!ok) {
                botSay(account, "Нужен .tgs, .png или .webp. Или /skip");
                return;
            }
            finishGift(account, copyKeep(f, "gift_" + pendingDef.id, lower));
        } else if (pendingKind.equals("badge") && pendingBadge != null) {
            if (!ok) {
                botSay(account, "Нужен .tgs, .png или .webp. Или /skip");
                return;
            }
            finishBadge(account, copyKeep(f, "badge_" + pendingBadge.id, lower));
        } else {
            botSay(account, "Файл получен, но я сейчас ничего не жду. Начните с /newgift или /newbadge");
        }
    }

    private static String copyKeep(File src, String base, String lowerName) {
        final String ext = lowerName.endsWith(".tgs") ? ".tgs" : lowerName.endsWith(".webp") ? ".webp" : ".png";
        final File out = new File(dir(), base + ext);
        try (FileInputStream in = new FileInputStream(src); FileOutputStream os = new FileOutputStream(out)) {
            final byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        } catch (Throwable t) {
            FileLog.e(t);
            return "";
        }
        return out.getAbsolutePath();
    }

    // ---------------------------------------------------------------- extras: media, welcome, bot info, mini app API

    private static ArrayList<TLRPC.TL_inputDialogPeer> peerList(TLRPC.TL_messages_getPeerDialogs q) {
        final ArrayList<TLRPC.TL_inputDialogPeer> out = new ArrayList<>();
        for (TLRPC.InputDialogPeer p : q.peers) {
            if (p instanceof TLRPC.TL_inputDialogPeer) {
                out.add((TLRPC.TL_inputDialogPeer) p);
            }
        }
        return out;
    }

    private static final java.util.LinkedHashMap<Long,Rec> stagedVideo = new java.util.LinkedHashMap<Long,Rec>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long,Rec> e) { return size()>128; }
    };

    private static Rec mediaRec(long to, TLRPC.InputMedia media, String caption) {
        if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            final long did = ((TLRPC.TL_inputMediaDocument) media).id.id;
            Rec video=stagedVideo.get(did);
            if (video!=null) {
                Rec copy=add(to,true,caption==null?"":caption);
                copy.mid=did; copy.mkind="doc"; copy.mpath=video.mpath; copy.mx=video.mx;
                copy.mmime=video.mmime; copy.mname=video.mname; copy.mw=video.mw; copy.mh=video.mh;
                save(); return copy;
            }
            final Pack spk = packOfItem(did);
            if (spk != null) {
                final PackItem sit = itemOf(spk, did);
                final Rec sr = add(to, true, caption == null ? "" : caption);
                sr.mkind = "sticker";
                sr.mid = did;
                sr.mpath = sit.file;
                sr.mname = sit.alt;
                sr.mmime = "image/webp";
                save();
                return sr;
            }
        }
        String fname = "file";
        File got = null;
        final TLRPC.InputFile inf = media == null ? null : media.file;
        if (media != null) {
            for (TLRPC.DocumentAttribute at : media.attributes) {
                if (at instanceof TLRPC.TL_documentAttributeFilename && at.file_name != null) {
                    fname = at.file_name;
                }
            }
        }
        if (inf != null && inf.name != null && fname.equals("file")) {
            fname = inf.name;
        }
        if (inf != null) {
            got = assemble(inf.id, Math.max(1, inf.parts), fname);
        }
        final Rec r = add(to, true, caption == null ? "" : caption);
        r.mname = fname;
        if (got != null && got.exists() && got.length() > 0) {
            r.mid = 8000000000000L + (random.nextLong() & 0xffffffffL);
            r.mpath = got.getAbsolutePath();
            r.mmime = media.mime_type == null ? "" : media.mime_type;
            r.mkind = "doc";
            for (TLRPC.DocumentAttribute at : media.attributes) {
                if (at instanceof TLRPC.TL_documentAttributeVideo) {
                    r.mx = "video:" + packTL(at);
                    r.mw = at.w;
                    r.mh = at.h;
                    if (r.mmime.isEmpty()) r.mmime = "video/mp4";
                } else if (at instanceof TLRPC.TL_documentAttributeAudio) {
                    final TLRPC.TL_documentAttributeAudio au = (TLRPC.TL_documentAttributeAudio) at;
                    r.mx = (au.voice ? "V" : "A") + "\t" + (au.title == null ? "" : au.title) + "\t" + (au.performer == null ? "" : au.performer);
                    r.mw = (int) au.duration;
                }
            }
            if (media instanceof TLRPC.TL_inputMediaUploadedPhoto) {
                final android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFile(got.getAbsolutePath(), o);
                if (o.outWidth > 0 && o.outHeight > 0) {
                    r.mkind = "photo";
                    r.mw = o.outWidth;
                    r.mh = o.outHeight;
                }
            }
            log("file received: " + fname + " (" + got.length() + " bytes, " + r.mkind + ")");
        } else {
            r.text = ("📎 " + fname + (r.text.isEmpty() ? "" : "\n" + r.text)).trim();
            log("file upload produced no data for " + fname);
        }
        save();
        return r;
    }

    private static void afterMedia(int account, Rec rec) {
        if (isOtherProfile(rec.peer)) {
            crossSend(account, rec);
            return;
        }
        if (rec.mkind.equals("sticker")) {
            return;
        }
        if (rec.peer == STICKERS_ID && !rec.mpath.isEmpty()) {
            stickersFile(account, new File(rec.mpath), rec.mkind.equals("photo") ? "photo.png" : rec.mname);
            return;
        }
        if (rec.peer != BOT_ID || rec.mpath.isEmpty()) {
            return;
        }
        final String nm = rec.mkind.equals("photo") ? "photo.png" : rec.mname;
        handleFile(account, new File(rec.mpath), nm);
    }

    private static void welcome(int account) {
        post(account, () -> welcomeNow(account), 2500);
    }

    private static void welcomeNow(int account) {
        if (lastOf(SYS_ID) == null) {
            sysSay(account, "Код для входа: " + CODE + ". Никому его не сообщайте.\n\nЭто локальная копия ButterGram: серверов Telegram здесь нет, поэтому сюда будут приходить системные уведомления о подарках, верификациях и коллекционных username.");
        }
        if (lastOf(FATHER_ID) == null) {
            say(account, FATHER_ID, "Я BotFather — бот, который создаёт ботов. Напишите /newbot, чтобы начать, или /help, чтобы увидеть все команды.", 900);
        }
        if (lastOf(FRAGMENT_ID) == null) {
            say(account, FRAGMENT_ID, "Я BFragment — здесь вы управляете коллекционными username: продаёте, покупаете, получаете офферы и передаёте. Напишите /help.", 1200);
        }
        if (lastOf(BOT_ID) == null) {
            botSay(account, "Привет! Я Gift Studio. Нажмите «Studio» слева от поля ввода, чтобы открыть мини-приложение, или напишите /help.");
        }
    }

    private static org.telegram.tgnet.tl.TL_bots.TL_botInfo botInfo() {
        final org.telegram.tgnet.tl.TL_bots.TL_botInfo bi = new org.telegram.tgnet.tl.TL_bots.TL_botInfo();
        bi.user_id = BOT_ID;
        bi.description = "Gift Studio — локальная студия ButterGram: подарки, верификации, коллекционные username и номера.";
        final String[][] cmds = {
                {"help", "Список команд"}, {"gifts", "Подарки в магазине"}, {"log", "Журнал ошибок"},
                {"studio", "Открыть мини-приложение"}, {"verify", "Синяя галочка"}, {"badges", "Верификации"}
        };
        for (String[] c : cmds) {
            final TLRPC.TL_botCommand bc = new TLRPC.TL_botCommand();
            bc.command = c[0];
            bc.description = c[1];
            bi.commands.add(bc);
        }
        final org.telegram.tgnet.tl.TL_bots.TL_botMenuButton mb = new org.telegram.tgnet.tl.TL_bots.TL_botMenuButton();
        mb.text = "Studio";
        mb.url = ButterGramStudio.origin(BOT_ID) + "/";
        bi.menu_button = mb;
        bi.verifier_settings = verifierSettings();
        bi.flags = 1 | 2 | 4 | 8 | (1 << 9);
        return bi;
    }

    static String miniApp(long id) {
        if (id == BOT_ID) return "index";
        if (id == FRAGMENT_ID) return "fragment";
        if (id == STICKERS_ID) return "stickers";
        return null;
    }

    private static final java.util.HashMap<String, String> thumbCache = new java.util.HashMap<>();

    private static synchronized String thumbOf(String path) {
        try {
            final File tf = new File(path);
            if (!tf.exists()) return null;
            final String key = path + tf.lastModified();
            final String hit = thumbCache.get(key);
            if (hit != null) return hit;
            Bitmap bm;
            if (path.toLowerCase().endsWith(".tgs")) {
                final org.telegram.ui.Components.RLottieNative n = org.telegram.ui.Components.RLottieNative.createFromFile(path);
                if (n == null) return null;
                bm = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888);
                n.getFrame(0, bm, true);
                n.recycle();
            } else {
                final Bitmap src = android.graphics.BitmapFactory.decodeFile(path);
                if (src == null) return null;
                bm = Bitmap.createScaledBitmap(src, 160, 160, true);
            }
            final java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.PNG, 100, bo);
            final String out = "data:image/png;base64," + android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
            thumbCache.put(key, out);
            return out;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    private static void refreshShop(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            for (int a = 0; a < 10; a++) {
                if (a != account && slotId(a) < 0) continue;
                try {
                    StarsController.getInstance(a).invalidateStarGifts();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        });
    }

    private static int colorOf(String hex) {
        try {
            return Integer.parseInt(hex.replace("#", ""), 16) & 0xffffff;
        } catch (Exception e) {
            return 0x808080;
        }
    }

    private static String hexOf(int c) {
        return String.format(java.util.Locale.US, "#%06x", c & 0xffffff);
    }

    private static void purge(int account, Def d) {
        try {
            final TLRPC.TL_document doc = makeDoc(account, d.id, d.glyph, false, d.file);
            FileLoader.getInstance(account).getPathToAttach(doc, true).delete();
            FileLoader.getInstance(account).getPathToAttach(doc, false).delete();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static String extOf(String name) {
        final String l = name == null ? "" : name.toLowerCase();
        return l.endsWith(".tgs") ? ".tgs" : l.endsWith(".webp") ? ".webp" : ".png";
    }

    private static JSONObject stateJson() throws Exception {
        final JSONObject o = new JSONObject();
        final JSONObject p = new JSONObject();
        p.put("name", prefs().getString("name", "ButterGram"));
        p.put("last", prefs().getString("lastname", ""));
        p.put("username", prefs().getString("username", ""));
        p.put("about", prefs().getString("about", ""));
        p.put("phone", prefs().getString("phone", ""));
        p.put("premium", prefs().getBoolean("premium", false));
        p.put("verified", prefs().getBoolean("verified", false));
        p.put("scam", prefs().getBoolean("scam", false));
        p.put("fake", prefs().getBoolean("fake", false));
        p.put("stars", prefs().getLong("stars", 100000L));
        p.put("gram", prefs().getLong("gram", 5000000000L));
        p.put("ava", avaId(selfId()) != 0 ? avaId(selfId()) : 0);
        p.put("badge", prefs().getLong("badge", 0));
        o.put("profile", p);
        o.put("txs", new JSONArray(prefs().getString("txs", "[]")));
        final JSONArray g = new JSONArray();
        for (Def d : defs) {
            final JSONObject j = new JSONObject();
            j.put("id", d.id);
            j.put("title", d.title);
            j.put("supply", d.supply);
            j.put("sold", d.sold);
            j.put("price", d.price);
            j.put("issuer", d.issuer);
            j.put("glyph", d.glyph);
            j.put("upgrade", d.upgrade);
            j.put("wl", d.wl);
            j.put("prem", d.prem);
            j.put("craft", d.craft);
            j.put("craftPct", d.craftPct);
            if (d.auc) {
                final JSONObject au = new JSONObject();
                au.put("on", true);
                au.put("start", d.aucStart);
                au.put("dur", d.aucDur);
                au.put("rounds", d.aucRounds);
                au.put("per", d.aucPer);
                au.put("min", d.aucMin);
                au.put("status", aucStatus(d));
                j.put("auc", au);
            }
            final JSONArray aj = new JSONArray();
            for (Attr at : d.attrs) {
                final JSONObject ao = new JSONObject();
                ao.put("id", at.id);
                ao.put("kind", at.kind);
                ao.put("name", at.name);
                ao.put("center", hexOf(at.center));
                ao.put("edge", hexOf(at.edge));
                ao.put("pattern", hexOf(at.pattern));
                ao.put("text", hexOf(at.text));
                ao.put("rarity", at.rarity);
                aj.put(ao);
            }
            j.put("attrs", aj);
            final JSONArray pj = new JSONArray();
            for (long[] pl : d.plans) {
                final JSONObject po = new JSONObject();
                po.put("num", pl[0]);
                po.put("m", pl[1]);
                po.put("p", pl[2]);
                po.put("b", pl[3]);
                pj.put(po);
            }
            j.put("plans", pj);
            j.put("next", d.upgraded + 1);
            j.put("file", !d.file.isEmpty());
            g.put(j);
        }
        o.put("gifts", g);
        final JSONArray mine = new JSONArray();
        for (MyGift m : myGifts) {
            final Def d = defById(m.def);
            final JSONObject j = new JSONObject();
            j.put("uid", m.uid);
            j.put("title", d == null ? "?" : d.title);
            j.put("glyph", d == null ? "🎁" : d.glyph);
            j.put("num", m.num);
            j.put("unique", m.unique);
            j.put("comment", m.comment);
            j.put("hidden", m.hidden);
            j.put("upgradable", !m.unique && d != null && d.upgrade > 0);
            j.put("def", m.def);
            j.put("aM", m.aM);
            j.put("aP", m.aP);
            j.put("aB", m.aB);
            j.put("bd", Math.abs(m.bd) % LIB_NAMES.length);
            mine.put(j);
        }
        o.put("mine", mine);
        final JSONArray lib = new JSONArray();
        for (int k = 0; k < LIB_NAMES.length; k++) {
            final JSONObject lo = new JSONObject();
            lo.put("name", LIB_NAMES[k]);
            lo.put("center", hexOf(LIB_CENTER[k] & 0xFFFFFF));
            lo.put("edge", hexOf(LIB_EDGE[k] & 0xFFFFFF));
            lib.put(lo);
        }
        o.put("lib", lib);
        final JSONArray b = new JSONArray();
        for (Badge x : badges) {
            final JSONObject j = new JSONObject();
            j.put("id", x.id);
            j.put("title", x.title);
            j.put("desc", x.desc);
            j.put("glyph", x.glyph);
            j.put("file", !x.file.isEmpty());
            b.put(j);
        }
        o.put("badges", b);
        final JSONObject c = new JSONObject();
        c.put("usernames", new JSONArray(prefs().getString("coll_users", "[]")));
        c.put("phone", prefs().getString("coll_phone", ""));
        c.put("vals", new JSONObject(world().getString("coll_vals", "{}")));
        o.put("coll", c);
        o.put("people", peopleJson());
        final JSONArray accs = new JSONArray();
        for (long pid : allProfiles()) {
            final SharedPreferences pp = prefsOf(pid);
            final JSONObject j = new JSONObject();
            j.put("id", pid);
            j.put("name", (pp.getString("name", "ButterGram") + " " + pp.getString("lastname", "")).trim());
            j.put("username", pp.getString("username", ""));
            j.put("phone", pp.getString("phone", ""));
            j.put("me", pid == selfId());
            j.put("online", slotOf(pid) >= 0);
            accs.put(j);
        }
        o.put("accounts", accs);
        final JSONArray cj = new JSONArray();
        for (Chat chat : chats) {
            final JSONObject j = new JSONObject();
            j.put("id", chat.id);
            j.put("title", chat.title);
            j.put("about", chat.about);
            j.put("username", chat.username);
            j.put("broadcast", chat.broadcast);
            j.put("ava", avaId(-chat.id) != 0);
            final JSONArray ma = new JSONArray();
            for (long m : chat.members) ma.put(m);
            j.put("members", ma);
            cj.put(j);
        }
        o.put("chats", cj);
        final JSONArray lg = new JSONArray();
        synchronized (ButterGramOffline.class) {
            for (String s : LOGS) {
                lg.put(s);
            }
        }
        o.put("logs", lg);
        return o;
    }

    static synchronized String api(String method, String path, String query, byte[] body) {
        return miniApi(acc(),path,query,body);
    }

    static synchronized String miniApi(int account, String path, String query, byte[] body) {
        if (slotId(account)<0) return "{\"ok\":false,\"error\":\"Профиль закрыт\"}";
        enter(account);
        load();
        try {
            if (path.equals("/api/state")) {
                return stateJson().toString();
            }
            if (path.equals("/api/thumb")) {
                String tk = "", tp = null;
                long tid = 0, ta = -1;
                if (query != null) {
                    for (String kv : query.split("&")) {
                        final int i = kv.indexOf('=');
                        if (i <= 0) continue;
                        final String kk = kv.substring(0, i), vv = kv.substring(i + 1);
                        if (kk.equals("kind")) tk = vv;
                        else if (kk.equals("id")) tid = Long.parseLong(vv);
                        else if (kk.equals("aid")) ta = Long.parseLong(vv);
                    }
                }
                final Def td = defById(tid);
                if (td != null) {
                    if (tk.equals("gift")) tp = td.file;
                    else {
                        for (Attr at : td.attrs) if (at.id == ta) tp = at.file;
                    }
                }
                final String png = tp == null || tp.isEmpty() ? null : thumbOf(tp);
                return png == null ? "{\"ok\":true,\"png\":\"\"}" : "{\"ok\":true,\"png\":\"" + png + "\"}";
            }
            if (path.equals("/api/file")) {
                final java.util.Map<String, String> q = new java.util.HashMap<>();
                if (query != null) {
                    for (String kv : query.split("&")) {
                        final int i = kv.indexOf('=');
                        if (i > 0) {
                            q.put(kv.substring(0, i), java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
                        }
                    }
                }
                final String kind = q.get("kind");
                final long id = Long.parseLong(q.get("id"));
                final String nm = q.get("name");
                if ("model".equals(kind) || "pattern".equals(kind) || "craftmodel".equals(kind)) {
                    final Def d = defById(id);
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final Attr a = new Attr();
                    a.id = d.attrCounter++;
                    a.kind = "model".equals(kind) ? 0 : "craftmodel".equals(kind) ? 3 : 1;
                    final String lb = q.get("label");
                    a.name = lb == null || lb.isEmpty() ? (a.kind == 0 ? "Model " : a.kind == 3 ? "Craft " : "Pattern ") + (a.id + 1) : lb;
                    final String rq = q.get("rarity");
                    if (rq != null && !rq.isEmpty()) a.rarity = Math.max(0, Math.min(1000, Integer.parseInt(rq)));
                    final File of = new File(dir(), "attr_" + id + "_" + a.id + extOf(nm));
                    try (FileOutputStream os = new FileOutputStream(of)) {
                        os.write(body);
                    }
                    a.file = of.getAbsolutePath();
                    d.attrs.add(a);
                    saveDefs();
                    refreshGifts(account);
                    log("mini app: " + kind + " '" + a.name + "' for gift " + id);
                    return "{\"ok\":true}";
                }
                final File out = new File(dir(), (kind + "_" + id) + extOf(nm));
                try (FileOutputStream os = new FileOutputStream(out)) {
                    os.write(body);
                }
                if ("gift".equals(kind)) {
                    final Def d = defById(id);
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    d.file = out.getAbsolutePath();
                    saveDefs();
                    purge(account, d);
                    refreshShop(account);
                    refreshGifts(account);
                } else {
                    final Badge b = badgeById(id);
                    if (b == null) return "{\"ok\":false,\"error\":\"no badge\"}";
                    b.file = out.getAbsolutePath();
                    // the client caches emoji documents by id, so a new file needs a new id
                    final long oldId = b.id;
                    b.id = 7300000000L + world().getInt("badge_counter", 0);
                    world().edit().putInt("badge_counter", world().getInt("badge_counter", 0) + 1).apply();
                    for (long pid : allProfiles()) {
                        if (prefsOf(pid).getLong("badge", 0) == oldId) prefsOf(pid).edit().putLong("badge", b.id).apply();
                    }
                    saveBadges();
                    applySelf(account);
                }
                log("mini app: file for " + kind + " " + id + " (" + body.length + " bytes)");
                return "{\"ok\":true}";
            }
            final JSONObject in = body != null && body.length > 0 ? new JSONObject(new String(body, "UTF-8")) : new JSONObject();
            if (path.equals("/api/fragment")) return fragmentApi(in).toString();
            if (path.equals("/api/stickers")) return stickersApi(account,in).toString();
            if (path.startsWith("/api/person/")) {
                final String pr = apiPeople(account, path, in);
                if (pr != null) return pr;
            }
            switch (path) {
                case "/api/gift/save": {
                    Def d = in.optLong("id", 0) != 0 ? defById(in.getLong("id")) : null;
                    final boolean isNew = d == null;
                    if (isNew) {
                        d = new Def();
                        d.id = 7200000000L + world().getInt("def_counter", 0);
                        world().edit().putInt("def_counter", world().getInt("def_counter", 0) + 1).apply();
                    }
                    final String oldGlyph = d.glyph;
                    d.title = in.optString("title", d.title).trim();
                    if (d.title.isEmpty()) d.title = "Gift";
                    d.supply = Math.max(0, in.optInt("supply", d.supply));
                    if (d.auc) d.supply = aucTotal(d);
                    d.price = Math.max(1, in.optLong("price", d.price));
                    d.upgrade = Math.max(0, in.optLong("upgrade", d.upgrade));
                    d.wl = in.optString("wl", d.wl).replaceAll("[^0-9,]", "");
                    d.prem = in.optBoolean("prem", d.prem);
                    d.craft = in.optBoolean("craft", d.craft);
                    d.craftPct = Math.max(1, Math.min(90, in.optInt("craftPct", d.craftPct)));
                    final String gl = in.optString("glyph", d.glyph).trim();
                    if (!gl.isEmpty()) d.glyph = gl;
                    d.issuer = in.optString("issuer", d.issuer).trim().toLowerCase();
                    if (isNew) {
                        defs.add(d);
                    } else if (!oldGlyph.equals(d.glyph)) {
                        purge(account, d);
                    }
                    saveDefs();
                    refreshShop(account);
                    refreshGifts(account);
                    return "{\"ok\":true,\"id\":" + d.id + "}";
                }
                case "/api/gift/delete": {
                    final Def d = defById(in.getLong("id"));
                    if (d != null) {
                        defs.remove(d);
                        saveDefs();
                        refreshShop(account);
                    }
                    return "{\"ok\":true}";
                }
                case "/api/gift/give": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final boolean unique = in.optBoolean("unique", true);
                    final int count = Math.max(1, Math.min(50, in.optInt("count", 1)));
                    for (int i = 0; i < count; i++) {
                        d.sold++;
                        addMyGift(account, d, unique, unique, 0, in.optString("comment", ""), in.optBoolean("hidden", false));
                    }
                    saveDefs();
                    refreshShop(account);
                    return "{\"ok\":true}";
                }
                case "/api/gift/clear":
                    myGifts.clear();
                    saveMyGifts();
                    refreshGifts(account);
                    return "{\"ok\":true}";
                case "/api/badge/save": {
                    Badge b = in.optLong("id", 0) != 0 ? badgeById(in.getLong("id")) : null;
                    if (b == null) {
                        b = new Badge();
                        b.id = 7300000000L + world().getInt("badge_counter", 0);
                        world().edit().putInt("badge_counter", world().getInt("badge_counter", 0) + 1).apply();
                        badges.add(b);
                    }
                    b.title = in.optString("title", b.title).trim();
                    if (b.title.isEmpty()) b.title = "Badge";
                    b.desc = in.optString("desc", b.desc).trim();
                    final String gl = in.optString("glyph", b.glyph).trim();
                    if (!gl.isEmpty()) b.glyph = gl;
                    saveBadges();
                    applySelf(account);
                    return "{\"ok\":true,\"id\":" + b.id + "}";
                }
                case "/api/badge/delete": {
                    final Badge b = badgeById(in.getLong("id"));
                    if (b != null) {
                        badges.remove(b);
                        saveBadges();
                        if (prefs().getLong("badge", 0) == b.id) {
                            prefs().edit().putLong("badge", 0).apply();
                        }
                        applySelf(account);
                    }
                    return "{\"ok\":true}";
                }
                case "/api/badge/set": {
                    final long id = in.optLong("id", 0);
                    prefs().edit().putLong("badge", badgeById(id) == null ? 0 : id).apply();
                    applySelf(account);
                    if (id != 0) {
                        final Badge b = badgeById(id);
                        if (b != null) sysSay(account, "В вашем профиле показана верификация «" + b.title + "».");
                    }
                    return "{\"ok\":true}";
                }
                case "/api/profile": {
                    final SharedPreferences.Editor ed = prefs().edit();
                    if (in.has("name")) ed.putString("name", in.getString("name").trim());
                    if (in.has("last")) ed.putString("lastname", in.getString("last").trim());
                    if (in.has("username")) ed.putString("username", in.getString("username").replace("@", "").trim());
                    if (in.has("about")) ed.putString("about", in.getString("about"));
                    if (in.has("phone")) ed.putString("phone", in.getString("phone").replaceAll("[^0-9]", ""));
                    if (in.has("premium")) ed.putBoolean("premium", in.getBoolean("premium"));
                    if (in.has("verified")) ed.putBoolean("verified", in.getBoolean("verified"));
                    if (in.has("scam")) ed.putBoolean("scam", in.getBoolean("scam"));
                    if (in.has("fake")) ed.putBoolean("fake", in.getBoolean("fake"));
                    if (in.has("stars")) ed.putLong("stars", Math.max(0, in.getLong("stars")));
                    if (in.has("gram")) ed.putLong("gram", Math.max(0, in.getLong("gram")));
                    ed.apply();
                    applySelf(account);
                    return "{\"ok\":true}";
                }
                case "/api/coll/value": {
                    final String k0 = in.getString("kind");
                    String v0 = in.optString("value", "").replace("@", "").trim().toLowerCase();
                    if (!k0.equals("username")) v0 = v0.replaceAll("[^0-9]", "");
                    final JSONObject all = new JSONObject(world().getString("coll_vals", "{}"));
                    final JSONObject one = new JSONObject();
                    one.put("ton", Math.max(0, in.optDouble("ton", 0)));
                    one.put("date", now());
                    all.put((k0.equals("username") ? "u:" : "p:") + v0, one);
                    world().edit().putString("coll_vals", all.toString()).apply();
                    return "{\"ok\":true}";
                }
                case "/api/coll": {
                    final String kind = in.getString("kind");
                    final String val = in.optString("value", "").replace("@", "").trim();
                    final boolean remove = in.optBoolean("remove", false);
                    String digits=val.replaceAll("[^0-9]","");
                    if (!digits.isEmpty() && !digits.startsWith("888")) digits="888"+digits;
                    String asset=kind.equals("username")?val:"+"+digits;
                    if (kind.equals("username") && !val.matches("[a-zA-Z0-9_]{1,32}")) throw failure("USERNAME_INVALID");
                    if (remove && !unameHas(selfId(),asset) || !remove && unameOwner(asset)!=0) throw failure("COLLECTIBLE_OWNER_INVALID");
                    if (auctionFor(asset)!=null) throw failure("AUCTION_ACTIVE");
                    if (remove) {
                        closeOffers(asset);
                        JSONObject v=unameVals(asset); v.remove("sale"); unameSaveVals(asset,v);
                    }
                    if (!remove && in.has("ton") && !val.isEmpty()) {
                        final String vk = kind.equals("username") ? "u:" + val.toLowerCase() : "p:" + (val.replaceAll("[^0-9]", "").startsWith("888") || val.replaceAll("[^0-9]", "").isEmpty() ? val.replaceAll("[^0-9]", "") : "888" + val.replaceAll("[^0-9]", ""));
                        final JSONObject all = new JSONObject(world().getString("coll_vals", "{}"));
                        final JSONObject one = new JSONObject();
                        one.put("ton", Math.max(0, in.optDouble("ton", 0)));
                        one.put("date", now());
                        all.put(vk, one);
                        world().edit().putString("coll_vals", all.toString()).apply();
                    }
                    if (kind.equals("username")) {
                        final ArrayList<String> list = collUsernames();
                        if (remove) {
                            list.remove(val);
                        } else if (!val.isEmpty() && !list.contains(val)) {
                            list.add(val);
                        }
                        prefs().edit().putString("coll_users", new JSONArray(list).toString()).apply();
                        if (!remove && !val.isEmpty()) {
                            sysSay(account, "Коллекционный username @" + val + " теперь принадлежит вам.");
                        }
                    } else {
                        String num = val.replaceAll("[^0-9]", "");
                        if (remove) {
                            num = "";
                        } else if (num.isEmpty()) {
                            num = "888" + (10000000 + random.nextInt(89999999));
                        } else if (!num.startsWith("888")) {
                            num = "888" + num;
                        }
                        java.util.Set<String> inventory=numbers(selfId());
                        if (remove) inventory.remove(digits);
                        else {
                            if (!num.matches("888[0-9]{1,15}") || unameOwner("+"+num)!=0) throw failure("PHONE_NUMBER_INVALID");
                            inventory.add(num);
                        }
                        prefs().edit().putStringSet("numbers",inventory).putString("coll_phone",num).apply();
                        if (!num.isEmpty()) {
                            sysSay(account, "Коллекционный номер +" + num + " теперь ваш.");
                        }
                    }
                    applySelf(account);
                    return "{\"ok\":true}";
                }
                case "/api/msg": {
                    final String text = in.optString("text", "");
                    if (!text.isEmpty()) {
                        if ("bot".equals(in.optString("to", "sys"))) botSay(account, text);
                        else sysSay(account, text);
                    }
                    return "{\"ok\":true}";
                }
                case "/api/avatar": {
                    final String tgt = in.optString("target", "self");
                    final long uid = tgt.equals("self") ? selfId() : tgt.startsWith("c") ? -Long.parseLong(tgt.substring(1)) : Long.parseLong(tgt);
                    if (uid < 0 ? chatById(-uid) == null : uid != selfId() && personById(uid) == null) return "{\"ok\":false,\"error\":\"no such person\"}";
                    if (in.optBoolean("clear", false)) {
                        clearAvatar(account, uid);
                        return "{\"ok\":true}";
                    }
                    final String b64 = in.optString("data", "");
                    final int comma = b64.indexOf(',');
                    final byte[] raw = android.util.Base64.decode(comma >= 0 ? b64.substring(comma + 1) : b64, android.util.Base64.DEFAULT);
                    final File tmp = new File(dir(), "ava_upload.bin");
                    try (FileOutputStream os = new FileOutputStream(tmp)) {
                        os.write(raw);
                    }
                    return setAvatar(account, uid, tmp) ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"bad image\"}";
                }
                case "/api/attr/backdrop": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final Attr a = new Attr();
                    a.id = d.attrCounter++;
                    a.kind = 2;
                    a.name = in.optString("name", "").isEmpty() ? "Backdrop " + (a.id + 1) : in.getString("name");
                    a.center = colorOf(in.optString("center", "#3b82f6"));
                    a.edge = colorOf(in.optString("edge", "#1e3a8a"));
                    a.pattern = colorOf(in.optString("pattern", "#60a5fa"));
                    a.text = colorOf(in.optString("text", "#ffffff"));
                    a.rarity = Math.max(0, Math.min(1000, in.optInt("rarity", 0)));
                    d.attrs.add(a);
                    saveDefs();
                    refreshGifts(account);
                    return "{\"ok\":true}";
                }
                case "/api/attr/libpattern": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final String[] keys = in.optString("key", "").equals("all") ? new String[]{"crab", "pig", "cow", "hamster", "peacock"} : new String[]{in.optString("key", "")};
                    for (String key : keys) {
                        if (!key.matches("[a-z]+")) continue;
                        final String title = Character.toUpperCase(key.charAt(0)) + key.substring(1);
                        boolean have = false;
                        for (Attr x : d.attrs) {
                            if (x.kind == 1 && title.equals(x.name)) have = true;
                        }
                        if (have) continue;
                        final Attr a = new Attr();
                        a.id = d.attrCounter++;
                        a.kind = 1;
                        a.name = title;
                        final File of = new File(dir(), "attr_" + d.id + "_" + a.id + ".tgs");
                        try (java.io.InputStream is = ApplicationLoader.applicationContext.getAssets().open("studio/patterns/" + key + ".tgs");
                             FileOutputStream os = new FileOutputStream(of)) {
                            final byte[] buf = new byte[16384];
                            int n;
                            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        }
                        a.file = of.getAbsolutePath();
                        d.attrs.add(a);
                    }
                    saveDefs();
                    refreshGifts(account);
                    return "{\"ok\":true}";
                }
                case "/api/auction/start": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    if (d.auc) aucStop(d);
                    d.auc = true;
                    d.aucStart = now() + (int) Math.round(Math.max(0, in.optDouble("start", 0)) * 60);
                    d.aucDur = Math.max(10, (int) Math.round(in.optDouble("dur", 5) * 60));
                    d.aucRounds = Math.max(1, Math.min(50, in.optInt("rounds", 3)));
                    d.aucPer = Math.max(1, Math.min(50, in.optInt("per", 2)));
                    d.aucMin = Math.max(1, in.optLong("min", 50));
                    d.supply = aucTotal(d);
                    final Auc fresh = new Auc();
                    fresh.ver = now();
                    aucSave(d.id, fresh);
                    saveDefs();
                    aucPush(d);
                    aucArm(d);
                    refreshShop(account);
                    return "{\"ok\":true}";
                }
                case "/api/auction/stop": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    aucStop(d);
                    refreshShop(account);
                    refreshAuctionShop();
                    return "{\"ok\":true}";
                }
                case "/api/attr/rarity": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final long aid = in.getLong("aid");
                    for (Attr x : d.attrs) {
                        if (x.id == aid) x.rarity = Math.max(0, Math.min(1000, in.optInt("rarity", 0)));
                    }
                    saveDefs();
                    return "{\"ok\":true}";
                }
                case "/api/attr/del": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final long aid = in.getLong("aid");
                    d.attrs.removeIf(x -> x.id == aid);
                    saveDefs();
                    refreshGifts(account);
                    return "{\"ok\":true}";
                }
                case "/api/chat/save": {
                    final long cid = in.optLong("id", 0);
                    Chat c = cid != 0 ? chatById(cid) : null;
                    final ArrayList<Long> mem = new ArrayList<>();
                    final JSONArray ma = in.optJSONArray("members");
                    if (ma != null) {
                        for (int i = 0; i < ma.length(); i++) mem.add(ma.getLong(i));
                    }
                    if (c == null) {
                        c = createChat(in.optString("title", ""), in.optString("about", ""), in.optBoolean("broadcast", false), mem);
                        c.username = in.optString("username", "").replace("@", "");
                        saveChats();
                        for (long mm : mem) notifyMember(account, c, mm);
                        final Rec cr = createRec(c);
                        deliver(account, cr, false);
                        return "{\"ok\":true,\"id\":" + c.id + "}";
                    }
                    c.title = in.optString("title", c.title);
                    c.about = in.optString("about", c.about);
                    c.username = in.optString("username", c.username).replace("@", "");
                    c.members.clear();
                    c.members.addAll(mem);
                    saveChats(false);
                    for (long mm : mem) notifyMember(account, c, mm);
                    pushChat(account, c);
                    return "{\"ok\":true,\"id\":" + c.id + "}";
                }
                case "/api/chat/say": {
                    final Chat c = chatById(in.getLong("id"));
                    if (c == null) return "{\"ok\":false,\"error\":\"нет чата\"}";
                    final Rec r = add(-c.id, false, in.getString("text"));
                    r.from = in.optLong("person", 0);
                    save();
                    deliver(account, r, true);
                    return "{\"ok\":true}";
                }
                case "/api/chat/delete": {
                    final long cid = in.getLong("id");
                    final Chat c = chatById(cid);
                    if (c != null) {
                        chats.remove(c);
                        saveChats(false);
                        records.removeIf(x -> x.peer == -cid);
                        save();
                        MessagesStorage.getInstance(account).deleteDialog(-cid, 0);
                    }
                    return "{\"ok\":true}";
                }
                case "/api/wallet": {
                    final JSONObject o = new JSONObject();
                    o.put("stars", prefs().getLong("stars", 100000L));
                    o.put("gram", prefs().getLong("gram", 5000000000L));
                    o.put("txs", new JSONArray(prefs().getString("txs", "[]")));
                    return o.toString();
                }
                case "/api/wallet/set": {
                    final boolean ton = in.optString("cur", "stars").equals("gram");
                    final long old = prefs().getLong(ton ? "gram" : "stars", ton ? 5000000000L : 100000L);
                    final long nv = ton ? Math.max(0, Math.round(in.optDouble("value", 0) * 1e9)) : Math.max(0, in.optLong("value", 0));
                    if (ton) setGram(account, nv); else setStars(account, nv);
                    if (nv != old) tx(account, nv - old, ton, nv > old ? "Пополнение" : "Списание", in.optString("note", "Ручное изменение"), 0);
                    return "{\"ok\":true}";
                }
                case "/api/tx/add": {
                    final boolean ton = in.optString("cur", "stars").equals("gram");
                    final long amt = ton ? Math.round(in.optDouble("amount", 0) * 1e9) : in.optLong("amount", 0);
                    final long cur = prefs().getLong(ton ? "gram" : "stars", ton ? 5000000000L : 100000L);
                    final long nv = Math.max(0, cur + amt);
                    if (ton) setGram(account, nv); else setStars(account, nv);
                    tx(account, nv - cur, ton, in.optString("title", amt >= 0 ? "Поступление" : "Трата"), in.optString("note", ""), 0);
                    return "{\"ok\":true}";
                }
                case "/api/tx/clear":
                    prefs().edit().putString("txs", "[]").apply();
                    walletRefresh(account);
                    return "{\"ok\":true}";
                case "/api/mine/attrs": {
                    final MyGift m = myGiftByUid(in.getLong("uid"));
                    if (m == null) return "{\"ok\":false,\"error\":\"нет подарка\"}";
                    m.aM = in.optLong("m", 0);
                    m.aP = in.optLong("p", 0);
                    m.aB = in.optLong("b", 0);
                    saveMyGifts();
                    refreshGifts(account);
                    log("attrs set for " + m.uid + " " + m.aM + "/" + m.aP + "/" + m.aB);
                    return "{\"ok\":true}";
                }
                case "/api/plan/set": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final long num = in.optLong("num", 0);
                    if (num <= 0) return "{\"ok\":false,\"error\":\"укажите номер\"}";
                    d.plans.removeIf(p -> p[0] == num);
                    d.plans.add(new long[]{num, in.optLong("m", 0), in.optLong("p", 0), in.optLong("b", 0)});
                    saveDefs();
                    return "{\"ok\":true}";
                }
                case "/api/plan/del": {
                    final Def d = defById(in.getLong("id"));
                    if (d == null) return "{\"ok\":false,\"error\":\"no gift\"}";
                    final long num = in.optLong("num", 0);
                    d.plans.removeIf(p -> p[0] == num);
                    saveDefs();
                    return "{\"ok\":true}";
                }
                case "/api/mine/upgrade": {
                    final MyGift m = myGiftByUid(in.getLong("uid"));
                    if (m == null || m.unique) return "{\"ok\":false,\"error\":\"нельзя улучшить\"}";
                    m.unique = true;
                    m.pinned = false;
                    final Def ud = defById(m.def);
                    if (ud != null) {
                        ud.upgraded++;
                        if (m.aucNum > 0) {
                            m.num = m.aucNum;
                            if (ud.upgraded < m.num) ud.upgraded = m.num;
                        } else {
                            m.num = ud.upgraded;
                        }
                        applyPlan(ud, m);
                        saveDefs();
                    }
                    saveMyGifts();
                    refreshGifts(account);
                    return "{\"ok\":true}";
                }
                case "/api/logs/clear":
                    synchronized (ButterGramOffline.class) {
                        LOGS.clear();
                    }
                    return "{\"ok\":true}";
                default:
                    return "{\"ok\":false,\"error\":\"unknown\"}";
            }
        } catch (Throwable t) {
            FileLog.e(t);
            log("api " + path + " failed: " + t);
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    // ---------------------------------------------------------------- people (fake accounts) and local BotFather

    private static final long FATHER_ID = 93372553L;

    private static final class Person {
        long id;
        String first = "";
        String last = "";
        String username = "";
        String about = "";
        String reply = "";
        boolean bot;
        boolean verified;
        boolean premium;
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Person> persons = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static void loadPersons() {
        try {
            final JSONArray arr = new JSONArray(world().getString("persons", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.getJSONObject(i);
                final Person p = new Person();
                p.id = o.getLong("id");
                p.first = o.optString("first", "");
                p.last = o.optString("last", "");
                p.username = o.optString("username", "");
                p.about = o.optString("about", "");
                p.reply = o.optString("reply", "");
                p.bot = o.optBoolean("bot", false);
                p.verified = o.optBoolean("verified", false);
                p.premium = o.optBoolean("premium", false);
                persons.add(p);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void savePersons() {
        try {
            final JSONArray arr = new JSONArray();
            for (Person p : persons) {
                final JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("first", p.first);
                o.put("last", p.last);
                o.put("username", p.username);
                o.put("about", p.about);
                o.put("reply", p.reply);
                o.put("bot", p.bot);
                o.put("verified", p.verified);
                o.put("premium", p.premium);
                arr.put(o);
            }
            world().edit().putString("persons", arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static Person personById(long id) {
        for (Person p : persons) {
            if (p.id == id) return p;
        }
        return null;
    }

    private static TLRPC.Peer releasedBy(Def d) {
        final String is = d.issuer == null ? "" : d.issuer.trim().replace("@", "");
        if (is.isEmpty()) return null;
        if (is.equalsIgnoreCase("bot")) return peer(BOT_ID);
        if (is.equalsIgnoreCase("me")) return peer(legacyId());
        final Person p = personByUsername(is);
        if (p != null) return peer(p.id);
        if (is.equalsIgnoreCase("GiftStudioBot")) return peer(BOT_ID);
        try {
            for (long pid : allProfiles()) {
                if (is.equalsIgnoreCase(prefsOf(pid).getString("username", ""))) return peer(pid);
                final JSONArray cu = new JSONArray(prefsOf(pid).getString("coll_users", "[]"));
                for (int k = 0; k < cu.length(); k++) {
                    if (is.equalsIgnoreCase(cu.getString(k))) return peer(pid);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    private static Person personByUsername(String u) {
        for (Person p : persons) {
            if (!p.username.isEmpty() && p.username.equalsIgnoreCase(u)) return p;
        }
        return null;
    }

    private static long newPersonId() {
        final long id = 8000000001L + world().getInt("person_counter", 0);
        world().edit().putInt("person_counter", world().getInt("person_counter", 0) + 1).apply();
        return id;
    }

    private static TLRPC.TL_user personUser(Person p) {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = p.id;
        u.access_hash = 1;
        u.first_name = p.first;
        u.last_name = p.last.isEmpty() ? null : p.last;
        u.username = p.username.isEmpty() ? null : p.username;
        u.bot = p.bot;
        u.bot_nochats = p.bot;
        u.bot_info_version = p.bot ? 1 : 0;
        u.verified = p.verified;
        u.premium = p.premium;
        u.contact = true;
        u.bot_verification_icon = verIconOf(p.id);
        if (isOtherProfile(p.id)) u.emoji_status = emojiStatusOf(prefsOf(p.id));
        u.photo = profilePhotoOf(p.id);
        u.status = new TLRPC.TL_userStatusRecently();
        fixFlags(u);
        return u;
    }

    private static TLRPC.TL_user fatherUser() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = FATHER_ID;
        u.access_hash = 1;
        u.first_name = "BotFather";
        u.username = "BotFather";
        u.bot = true;
        u.bot_nochats = true;
        u.bot_info_version = 1;
        u.verified = true;
        u.contact = true;
        u.status = new TLRPC.TL_userStatusRecently();
        fixFlags(u);
        return u;
    }

    private static TLRPC.User userOf(long id) {
        if (id == BOT_ID) return bot();
        if (id == SYS_ID) return sysUser();
        if (id == FATHER_ID) return fatherUser();
        if (id == STICKERS_ID) return stickersUser();
        if (id == FRAGMENT_ID) return fragmentUser();
        final Person p = personById(id);
        if (p != null) return personUser(p);
        if (isOtherProfile(id)) return localUser(id);
        return null;
    }

    /** Another local account, shown to the active one as an ordinary user. */
    private static TLRPC.TL_user localUser(long id) {
        final SharedPreferences pp = prefsOf(id);
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = id;
        u.access_hash = 1;
        u.first_name = pp.getString("name", "ButterGram");
        u.send_paid_messages_stars = pp.getLong("paid_price", 0);
        final String ln = pp.getString("lastname", "");
        u.last_name = ln.isEmpty() ? null : ln;
        final String un = pp.getString("username", "");
        u.username = un.isEmpty() ? null : un;
        final String cph = pp.getString("coll_phone", "");
        final String ph0 = cph.isEmpty() ? pp.getString("phone", "") : cph;
        if (!ph0.isEmpty()) u.phone = ph0;
        u.usernames = new ArrayList<>();
        try {
            final JSONArray cu = new JSONArray(pp.getString("coll_users", "[]"));
            boolean seen = false;
            for (int k = 0; k < cu.length(); k++) {
                final TLRPC.TL_username tu = new TLRPC.TL_username();
                tu.active = true;
                tu.editable = false;
                tu.username = cu.getString(k);
                u.usernames.add(tu);
                if (tu.username.equalsIgnoreCase(un)) seen = true;
            }
            if (cu.length() > 0 && !un.isEmpty() && !seen) {
                final TLRPC.TL_username tu = new TLRPC.TL_username();
                tu.active = true;
                tu.editable = true;
                tu.username = un;
                u.usernames.add(0, tu);
            }
            if (u.username == null && cu.length() > 0) u.username = cu.getString(0);
        } catch (Exception e) {
            FileLog.e(e);
        }
        u.verified = pp.getBoolean("verified", false);
        u.premium = pp.getBoolean("premium", false);
        u.contact = true;
        u.bot_verification_icon = verIconOf(id);
        if (isOtherProfile(id)) u.emoji_status = emojiStatusOf(prefsOf(id));
        u.photo = profilePhotoOf(id);
        u.status = new TLRPC.TL_userStatusRecently();
        fixFlags(u);
        return u;
    }

    private static void crossSend(int account, Rec mine) {
        final long from = selfId();
        final long to = mine.peer;
        Utilities.stageQueue.postRunnable(() -> {
            synchronized (ButterGramOffline.class) {
                try {
                    enterProfile(to);
                    final Rec r = add(from, false, mine.text);
                    r.mkind = mine.mkind;
                    r.mpath = mine.mpath;
                    r.mname = mine.mname;
                    r.mmime = mine.mmime;
                    r.mw = mine.mw;
                    r.mh = mine.mh;
                    r.mid = mine.mid;
                    r.mx = mine.mx;
                    r.paid = mine.paid;
                    save();
                    final int slot = slotOf(to);
                    if (slot >= 0 && !mine.automatic) autoRespond(slot,from,r);
                    log("local message " + from + " -> " + to + " slot " + slot);
                    if (slot >= 0) {
                        deliver(slot, r, true);
                    }
                    if (mine.paid > 0) {
                        final Rec sv = add(SYS_ID, false, "Вам написали платное сообщение (" + mine.paid + " звёзд). Начислено: " + (mine.paid * 85 / 100) + " звёзд.");
                        save();
                        if (slot >= 0) deliver(slot, sv, true);
                        log("paid notice to profile " + to + " slot " + slot);
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                    log("crossSend failed: " + t);
                } finally {
                    enter(account);
                }
            }
        }, 150);
    }

    private static void transferGift(int account, MyGift m, long to) {
        if (m == null) {
            throw new IllegalStateException("ERR:STARGIFT_ID_INVALID");
        }
        myGifts.remove(m);
        saveMyGifts();
        refreshGifts(account);
        final Def td = defById(m.def);
        if (td != null && m.unique && to != selfId() && to > 0) giftEvent(account, td, m, to, "t", true);
        if (to != selfId() && isOtherProfile(to)) {
            final MyGift c = new MyGift();
            c.uid = m.uid;
            c.def = m.def;
            c.num = m.num;
            c.unique = m.unique;
            c.bd = m.bd;
            c.crafted = m.crafted;
            c.craftAttr = m.craftAttr;
            c.from = selfId();
            c.comment = m.comment;
            c.date = now();
            Utilities.stageQueue.postRunnable(() -> {
                synchronized (ButterGramOffline.class) {
                    try {
                        enterProfile(to);
                        myGifts.add(c);
                        saveMyGifts();
                    } catch (Throwable t) {
                        FileLog.e(t);
                    } finally {
                        enter(account);
                    }
                }
            }, 300);
        }
        log("gift " + m.uid + " transferred to " + to);
    }

    private static void crossGift(int account, Def d, MyGift mg, long to) {
        final long from = selfId();
        Utilities.stageQueue.postRunnable(() -> {
            synchronized (ButterGramOffline.class) {
                try {
                    enterProfile(to);
                    final int slot = slotOf(to);
                    if (slot >= 0) {
                        addMyGift(slot, d, false, false, from, mg.comment, mg.hidden, mg.uid);
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    enter(account);
                }
            }
        }, 300);
    }

    private static long toId(TLRPC.InputPeer p) {
        if (p instanceof TLRPC.TL_inputPeerSelf) return selfId();
        if (p instanceof TLRPC.TL_inputPeerUser) return p.user_id;
        if (p instanceof TLRPC.TL_inputPeerChannel) return -p.channel_id;
        return BOT_ID;
    }

    private static void say(int account, long peerId, String text, int delay) {
        post(account, () -> {
            final Rec r = add(peerId, false, text);
            deliver(account, r, true);
        }, delay);
    }


    // ---------------------------------------------------------------- BFragment: collectible usernames market

    private static final long FRAGMENT_ID = 8100000002L;
    private static final long NANO = 1_000_000_000L;

    private static TLRPC.TL_user fragmentUser() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = FRAGMENT_ID;
        u.access_hash = 1;
        u.first_name = "BFragment";
        u.username = "BFragment";
        u.bot = true;
        u.bot_nochats = true;
        u.bot_info_version = 1;
        u.verified = true;
        u.contact = true;
        u.status = new TLRPC.TL_userStatusRecently();
        fixFlags(u);
        return u;
    }

    private static String plabel(long pid) {
        final SharedPreferences sp = prefsOf(pid);
        final String n = sp.getString("name", "");
        final String l = sp.getString("lastname", "");
        final String r = (n + " " + l).trim();
        return r.isEmpty() ? ("id" + pid) : r;
    }

    private static long profileByUsername(String un) {
        final String u = un.replace("@", "").trim();
        if (u.isEmpty()) return 0;
        for (long pid : allProfiles()) {
            if (prefsOf(pid).getString("username", "").equalsIgnoreCase(u)) return pid;
        }
        return 0;
    }

    private static boolean unameHas(long pid, String name) {
        if (name.startsWith("+")) return numbers(pid).contains(name.substring(1));
        try {
            final JSONArray a = new JSONArray(prefsOf(pid).getString("coll_users", "[]"));
            for (int i = 0; i < a.length(); i++) {
                if (a.getString(i).equalsIgnoreCase(name)) return true;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static long unameOwner(String name) {
        for (long pid : allProfiles()) {
            if (unameHas(pid, name)) return pid;
        }
        return 0;
    }

    private static JSONObject unameVals(String name) {
        try {
            final JSONObject o = new JSONObject(world().getString("coll_vals", "{}")).optJSONObject(assetKey(name));
            if (o != null) return o;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return new JSONObject();
    }

    private static void unameSaveVals(String name, JSONObject v) {
        try {
            final JSONObject all = new JSONObject(world().getString("coll_vals", "{}"));
            all.put(assetKey(name), v);
            world().edit().putString("coll_vals", all.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void unameSetList(long pid, ArrayList<String> list) {
        prefsOf(pid).edit().putString("coll_users", new JSONArray(list).toString()).apply();
    }

    private static void unameRefresh(long pid) {
        final int slot = slotOf(pid);
        if (slot >= 0) {
            post(slot, () -> {
                applySelf(slot);
                walletPush(slot);
            }, 150);
        }
    }

    private static void unameMove(String name, long from, long to, double paidGram) {
        if (name.startsWith("+")) {
            String phone=name.substring(1);
            java.util.Set<String> old=numbers(from), fresh=numbers(to);
            old.remove(phone); fresh.add(phone);
            SharedPreferences.Editor edit=prefsOf(from).edit().putStringSet("numbers",old);
            if (prefsOf(from).getString("coll_phone","").equals(phone)) edit.remove("coll_phone");
            edit.apply();
            prefsOf(to).edit().putStringSet("numbers",fresh).apply();
        } else {
        final ArrayList<String> fl = new ArrayList<>();
        try {
            final JSONArray a = new JSONArray(prefsOf(from).getString("coll_users", "[]"));
            for (int i = 0; i < a.length(); i++) {
                if (!a.getString(i).equalsIgnoreCase(name)) fl.add(a.getString(i));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        unameSetList(from, fl);
        if (prefsOf(from).getString("username", "").equalsIgnoreCase(name)) {
            prefsOf(from).edit().putString("username", "").apply();
        }
        final ArrayList<String> tl = new ArrayList<>();
        try {
            final JSONArray a = new JSONArray(prefsOf(to).getString("coll_users", "[]"));
            for (int i = 0; i < a.length(); i++) tl.add(a.getString(i));
        } catch (Exception e) {
            FileLog.e(e);
        }
        tl.add(name);
        unameSetList(to, tl);
        }
        final JSONObject v = unameVals(name);
        try {
            v.put("date", now());
            v.put("ton", paidGram);
            v.remove("sale");
            v.put("owner_since", now());
            JSONArray events=v.optJSONArray("history");
            if (events==null) events=new JSONArray();
            events.put(new JSONObject().put("date",now()).put("from",plabel(from)).put("to",plabel(to)).put("price",paidGram));
            v.put("history",events);
        } catch (Exception e) {
            FileLog.e(e);
        }
        unameSaveVals(name, v);
        unameRefresh(from);
        unameRefresh(to);
    }

    private static long wbalOf(long pid) {
        return prefsOf(pid).getLong("wbal", 0L);
    }

    private static void wbalAdd(long pid, long nano, String comment) {
        final SharedPreferences sp = prefsOf(pid);
        sp.edit().putLong("wbal", Math.max(0, sp.getLong("wbal", 0L) + nano)).apply();
        wtxAdd(sp, nano > 0, Math.abs(nano), 0, "", comment);
    }

    private static String fmtGram(double g) {
        String s = String.format(java.util.Locale.US, "%.2f", g);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    public static int unameBgGet(String name) {
        return unameVals(name).optInt("bg", -1);
    }

    public static void unameBgSet(String name, int idx) {
        synchronized (ButterGramOffline.class) {
            final JSONObject v = unameVals(name);
            try {
                v.put("bg", idx);
            } catch (Exception e) {
                FileLog.e(e);
            }
            unameSaveVals(name, v);
        }
    }

    private static void fragSay(long pid, String text, String kb) {
        final int slot = slotOf(pid);
        final Runnable mk = () -> {
            final Rec r = add(FRAGMENT_ID, false, text);
            r.mkb = kb == null ? "" : kb;
            save();
            if (slot >= 0) deliver(slot, r, true);
        };
        if (slot >= 0) {
            post(slot, mk, 300);
        } else {
            asProfile(pid, () -> {
                mk.run();
                return 0;
            });
        }
    }

    private static JSONArray uoffers() {
        try {
            return new JSONArray(world().getString("uoffers", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void uoffersSave(JSONArray a) {
        world().edit().putString("uoffers", a.toString()).apply();
    }

    private static long unameLastSweep;

    private static void unameSweep() {
        final long t = System.currentTimeMillis();
        if (t - unameLastSweep < 5000) return;
        unameLastSweep = t;
        try {
            final JSONArray a = uoffers();
            boolean ch = false;
            for (int i = 0; i < a.length(); i++) {
                final JSONObject o = a.getJSONObject(i);
                if (o.optString("state").equals("open") && o.optInt("exp") < now()) {
                    o.put("state", "expired");
                    ch = true;
                    final long from = o.getLong("from");
                    wbalAdd(from, o.getLong("nano"), "Оффер на @" + o.getString("name") + " истёк");
                    fragSay(from, "Оффер #" + o.getInt("id") + " на @" + o.getString("name") + " истёк. " + fmtGram(o.getLong("nano") / (double) NANO) + " GRAM возвращены.", null);
                    final long to = o.getLong("to");
                    fragSay(to, "Оффер #" + o.getInt("id") + " на ваш @" + o.getString("name") + " истёк.", null);
                }
            }
            if (ch) uoffersSave(a);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static JSONObject uofferById(JSONArray a, int id) throws Exception {
        for (int i = 0; i < a.length(); i++) {
            if (a.getJSONObject(i).getInt("id") == id) return a.getJSONObject(i);
        }
        return null;
    }

    /** Price in GRAM the current owner listed the username for, or -1. */
    public static double unameSale(String name) {
        return unameVals(name).optDouble("sale", -1);
    }

    public static double unameValue(String name) {
        return unameVals(name).optDouble("ton", 0);
    }

    public static int unameDate(String name) {
        return unameVals(name).optInt("date", 0);
    }

    /** Returns null on success or an error text. */
    private static String unameDo(long me, String op, String name, String arg1, String arg2) {
        try {
            name = name.replace("@", "").trim();
            final long owner = unameOwner(name);
            if (auctionFor(name)!=null && !op.equals("assign")) return "Идёт аукцион.";
            if (op.equals("sell") || op.equals("offer")) {
                long amount = gramAmount(arg1);
                if (amount<=0) return "Некорректная цена";
                arg1=java.math.BigDecimal.valueOf(amount,9).toPlainString();
            }
            switch (op) {
                case "sell": {
                    if (owner != me) return "Этот username вам не принадлежит.";
                    final double g = Double.parseDouble(arg1.replace(',', '.'));
                    if (g <= 0) return "Укажите цену больше нуля.";
                    final JSONObject v = unameVals(name);
                    v.put("sale", g);
                    unameSaveVals(name, v);
                    return null;
                }
                case "unsell": {
                    if (owner != me) return "Этот username вам не принадлежит.";
                    final JSONObject v = unameVals(name);
                    v.remove("sale");
                    unameSaveVals(name, v);
                    return null;
                }
                case "buy": {
                    if (owner == 0) return "У этого username нет владельца в ButterGram.";
                    if (owner == me) return "Это ваш username.";
                    final double g = unameSale(name);
                    if (!(g >= 0.000000001 && g <= 90000000)) return "Username не продаётся. Сделайте оффер: /offer " + name + " 100";
                    final long nano = Math.round(g * NANO);
                    if (wbalOf(me) < nano) return "Недостаточно GRAM на кошельке Money.";
                    wbalAdd(me, -nano, "Покупка @" + name);
                    wbalAdd(owner, nano * 98 / 100, "Продажа @" + name);
                    unameMove(name, owner, me, g);
                    closeOffers(name);
                    fragSay(owner, "Ваш @" + name + " куплен пользователем " + plabel(me) + " за " + fmtGram(g) + " GRAM. Вы получили " + fmtGram(g * 0.98) + " GRAM.", null);
                    return null;
                }
                case "transfer": {
                    if (owner != me) return "Этот username вам не принадлежит.";
                    long to = 0;
                    try {
                        to = Long.parseLong(arg1);
                    } catch (Exception ignore) {
                        to = profileByUsername(arg1);
                    }
                    if (to == 0 || !isProfile(to) || to == me) return "Получатель не найден.";
                    unameMove(name, me, to, unameValue(name));
                    closeOffers(name);
                    fragSay(to, plabel(me) + " передал вам username @" + name + ".", null);
                    return null;
                }
                case "assign": {
                    if (owner != me) return "Этот username вам не принадлежит.";
                    if (name.startsWith("+")) prefsOf(me).edit().putString("coll_phone",name.substring(1)).apply();
                    else prefsOf(me).edit().putString("username", name).apply();
                    unameRefresh(me);
                    return null;
                }
                case "offer": {
                    if (owner == 0) return "У этого username нет владельца в ButterGram.";
                    if (owner == me) return "Это ваш username.";
                    final double g = Double.parseDouble(arg1.replace(',', '.'));
                    int hours = 48;
                    try {
                        hours = Integer.parseInt(arg2);
                    } catch (Exception ignore) {
                    }
                    if (g <= 0) return "Укажите сумму больше нуля.";
                    final long nano = Math.round(g * NANO);
                    if (wbalOf(me) < nano) return "Недостаточно GRAM на кошельке Money.";
                    wbalAdd(me, -nano, "Оффер на @" + name);
                    final JSONArray a = uoffers();
                    final JSONObject o = new JSONObject();
                    final int id = world().getInt("uoffer_seq", 100) + 1;
                    world().edit().putInt("uoffer_seq", id).apply();
                    o.put("id", id);
                    o.put("name", name);
                    o.put("from", me);
                    o.put("to", owner);
                    o.put("nano", nano);
                    o.put("exp", now() + Math.min(720, Math.max(1,hours)) * 3600);
                    o.put("state", "open");
                    a.put(o);
                    uoffersSave(a);
                    fragSay(owner, plabel(me) + " предлагает " + fmtGram(g) + " GRAM за ваш username @" + name + ".\nВы получите " + fmtGram(g * 0.98) + " GRAM после комиссии. Оффер действует " + hours + " ч.",
                            "Reject,or:" + id + "|Accept,oa:" + id);
                    fragSay(me, "Вы предложили " + fmtGram(g) + " GRAM за @" + name + " (оффер #" + id + "). Если владелец не ответит за " + hours + " ч, GRAM вернутся автоматически.", "Cancel,oc:" + id);
                    return null;
                }
                case "accept":
                case "reject":
                case "cancel": {
                    final int id = Integer.parseInt(arg1);
                    final JSONArray a = uoffers();
                    final JSONObject o = uofferById(a, id);
                    if (o == null || !o.optString("state").equals("open")) return "Оффер уже закрыт.";
                    final long from = o.getLong("from");
                    final long to = o.getLong("to");
                    final String nm = o.getString("name");
                    final long nano = o.getLong("nano");
                    if (op.equals("cancel")) {
                        if (from != me) return "Это не ваш оффер.";
                        o.put("state", "cancelled");
                        uoffersSave(a);
                        wbalAdd(from, nano, "Оффер на @" + nm + " отменён");
                        fragSay(to, plabel(from) + " отозвал оффер на @" + nm + ".", null);
                        return null;
                    }
                    if (to != me) return "Это не ваш оффер.";
                    if (op.equals("reject")) {
                        o.put("state", "rejected");
                        uoffersSave(a);
                        wbalAdd(from, nano, "Оффер на @" + nm + " отклонён");
                        fragSay(from, "Владелец отклонил оффер на @" + nm + ". " + fmtGram(nano / (double) NANO) + " GRAM возвращены.", null);
                        return null;
                    }
                    if (auctionFor(nm)!=null) return "Идёт аукцион.";
                    if (!unameHas(me, nm)) return "Вы больше не владеете @" + nm + ".";
                    o.put("state", "accepted");
                    wbalAdd(me, nano * 98 / 100, "Продажа @" + nm);
                    unameMove(nm, me, from, nano / (double) NANO);
                    for (int i = 0; i < a.length(); i++) {
                        final JSONObject x = a.getJSONObject(i);
                        if (x != o && x.optString("state").equals("open") && x.getString("name").equalsIgnoreCase(nm)) {
                            x.put("state", "cancelled");
                            wbalAdd(x.getLong("from"), x.getLong("nano"), "Оффер на @" + nm + " закрыт");
                            fragSay(x.getLong("from"), "Оффер на @" + nm + " закрыт: username продан другому. GRAM возвращены.", null);
                        }
                    }
                    uoffersSave(a);
                    fragSay(from, "Ваш оффер принят! @" + nm + " теперь ваш (" + fmtGram(nano / (double) NANO) + " GRAM).", null);
                    return null;
                }
                default:
                    return "Неизвестное действие.";
            }
        } catch (NumberFormatException e) {
            return "Неверное число.";
        } catch (Exception e) {
            FileLog.e(e);
            return "Ошибка: " + e;
        }
    }

    /** Entry point for the username sheets in the UI. Returns null on success or an error text. */
    public static String unameAction(int account, String op, String name, String arg1, String arg2) {
        synchronized (ButterGramOffline.class) {
            enter(account);
            final String r = unameDo(selfId(), op, name, arg1 == null ? "" : arg1, arg2 == null ? "" : arg2);
            if (r == null) {
                walletPush(account);
                applySelf(account);
            }
            return r;
        }
    }

    /** Info for the username sheet: owner profile id (0 unknown), label, address, value, date, sale. */
    public static String[] unameInfo(int account, String name) {
        synchronized (ButterGramOffline.class) {
            enter(account);
            final long owner = unameOwner(name);
            return new String[]{
                String.valueOf(owner),
                owner == 0 ? "telegram-owner.ton" : plabel(owner),
                owner == 0 ? "" : walletAddrOf(owner),
                String.valueOf(unameValue(name)),
                String.valueOf(unameDate(name) == 0 ? now() - 86400L * 30 : unameDate(name)),
                String.valueOf(unameSale(name)),
                String.valueOf(selfId()),
                String.valueOf(wbalOf(selfId()))
            };
        }
    }

    public static ArrayList<String[]> unameProfiles(int account) {
        synchronized (ButterGramOffline.class) {
            enter(account);
            final ArrayList<String[]> out = new ArrayList<>();
            for (long pid : allProfiles()) {
                if (pid == selfId()) continue;
                out.add(new String[]{String.valueOf(pid), plabel(pid)});
            }
            return out;
        }
    }

    private static String fragmentCallback(int account, String data) {
        enter(account);
        final int k = data.indexOf(':');
        if (k < 0) return "";
        final String op = data.substring(0, k);
        final String arg = data.substring(k + 1);
        String real = "";
        switch (op) {
            case "oa":
                real = "accept";
                break;
            case "or":
                real = "reject";
                break;
            case "oc":
                real = "cancel";
                break;
            case "buy":
                real = "buy";
                break;
            default:
                return "";
        }
        final String err = real.equals("buy") ? unameDo(selfId(), "buy", arg, "", "") : unameDo(selfId(), real, "", arg, "");
        walletPush(account);
        if (err != null) return err;
        switch (real) {
            case "accept":
                return "Оффер принят. GRAM зачислены.";
            case "reject":
                return "Оффер отклонён.";
            case "cancel":
                return "Оффер отозван.";
            default:
                return "Готово! Username ваш.";
        }
    }

    private static void fragmentCommand(int account, String text) {
        final String t = text == null ? "" : text.trim();
        final String[] p = t.split("\\s+");
        final String c = p[0].toLowerCase().replaceAll("@.*$", "");
        final long me = selfId();
        switch (c) {
            case "/start":
            case "/help":
                say(account, FRAGMENT_ID, "BFragment — рынок коллекционных username.\n\n/usernames — ваши username\n/market — что продаётся\n/sell имя цена — выставить на продажу\n/unsell имя — снять с продажи\n/buy имя — купить по цене владельца\n/offer имя сумма [часы] — предложить свою цену (по умолчанию 48 ч)\n/offers — активные офферы\n/accept N, /reject N, /cancel N\n/transfer имя @пользователь — передать бесплатно\n/assign имя — сделать основным username\n/balance — баланс GRAM\n\nКомиссия при продаже 2%. Цены в GRAM.", 300);
                return;
            case "/balance":
                say(account, FRAGMENT_ID, "Баланс кошелька Money: " + fmtGram(wbalOf(me) / (double) NANO) + " GRAM.", 300);
                return;
            case "/usernames": {
                final StringBuilder sb = new StringBuilder();
                for (String u : collUsernames()) {
                    final double s = unameSale(u);
                    sb.append("@").append(u).append(" — куплен за ").append(fmtGram(unameValue(u))).append(" GRAM");
                    sb.append(s > 0 ? ", продаётся за " + fmtGram(s) + " GRAM" : "").append("\n");
                }
                say(account, FRAGMENT_ID, sb.length() == 0 ? "У вас нет коллекционных username. Купите на /market или получите в Gift Studio." : "Ваши username:\n" + sb, 300);
                return;
            }
            case "/market": {
                final StringBuilder sb = new StringBuilder();
                final StringBuilder kb = new StringBuilder();
                for (long pid : allProfiles()) {
                    if (pid == me) continue;
                    try {
                        final JSONArray a = new JSONArray(prefsOf(pid).getString("coll_users", "[]"));
                        for (int i = 0; i < a.length(); i++) {
                            final String u = a.getString(i);
                            final double s = unameSale(u);
                            sb.append("@").append(u).append(" — ").append(plabel(pid));
                            if (s > 0) {
                                sb.append(", цена ").append(fmtGram(s)).append(" GRAM");
                                if (kb.length() > 0) kb.append(";");
                                kb.append("Купить @").append(u).append(" · ").append(fmtGram(s)).append(",buy:").append(u);
                            } else {
                                sb.append(", не продаётся (можно /offer)");
                            }
                            sb.append("\n");
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
                final String body = sb.length() == 0 ? "Пока ни у кого из локальных профилей нет username." : "Username других профилей:\n" + sb;
                post(account, () -> {
                    final Rec r = add(FRAGMENT_ID, false, body);
                    r.mkb = kb.toString();
                    save();
                    deliver(account, r, true);
                }, 300);
                return;
            }
            case "/offers": {
                unameSweep();
                final StringBuilder sb = new StringBuilder();
                final StringBuilder kb = new StringBuilder();
                try {
                    final JSONArray a = uoffers();
                    for (int i = 0; i < a.length(); i++) {
                        final JSONObject o = a.getJSONObject(i);
                        if (!o.optString("state").equals("open")) continue;
                        final boolean incoming = o.getLong("to") == me;
                        if (!incoming && o.getLong("from") != me) continue;
                        sb.append("#").append(o.getInt("id")).append(incoming ? " входящий: " : " исходящий: ").append(fmtGram(o.getLong("nano") / (double) NANO)).append(" GRAM за @").append(o.getString("name")).append(incoming ? " от " + plabel(o.getLong("from")) : " → " + plabel(o.getLong("to"))).append("\n");
                        if (kb.length() > 0) kb.append(";");
                        if (incoming) kb.append("Reject #").append(o.getInt("id")).append(",or:").append(o.getInt("id")).append("|Accept #").append(o.getInt("id")).append(",oa:").append(o.getInt("id"));
                        else kb.append("Cancel #").append(o.getInt("id")).append(",oc:").append(o.getInt("id"));
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
                final String body = sb.length() == 0 ? "Активных офферов нет." : "Офферы:\n" + sb;
                post(account, () -> {
                    final Rec r = add(FRAGMENT_ID, false, body);
                    r.mkb = kb.toString();
                    save();
                    deliver(account, r, true);
                }, 300);
                return;
            }
            case "/sell":
            case "/unsell":
            case "/buy":
            case "/accept":
            case "/reject":
            case "/cancel":
            case "/assign":
            case "/transfer":
            case "/offer": {
                final String op = c.substring(1);
                if (p.length < 2) {
                    say(account, FRAGMENT_ID, "Не хватает аргументов. Напишите /help.", 300);
                    return;
                }
                final boolean idOp = op.equals("accept") || op.equals("reject") || op.equals("cancel");
                final String err = idOp
                        ? unameDo(me, op, "", p[1], "")
                        : unameDo(me, op, p[1], p.length > 2 ? p[2] : "", p.length > 3 ? p[3] : "");
                walletPush(account);
                applySelf(account);
                say(account, FRAGMENT_ID, err != null ? err : "Готово.", 300);
                return;
            }
            default:
                say(account, FRAGMENT_ID, "Не понимаю. Напишите /help.", 300);
        }
    }

    // ---------------------------------------------------------------- @stickers bot and sticker / emoji packs

    private static final long STICKERS_ID = 8100000001L;

    private static final class PackItem {
        long id;
        String file = "";
        String alt = "😀";
    }

    private static final class Pack {
        long id;
        String title = "";
        String shortName = "";
        boolean emoji;
        long owner;
        int ver = 1;
        final ArrayList<PackItem> items = new ArrayList<>();
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<Pack> packs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static String packsRaw = null;

    private static void loadPacks() {
        final String raw = world().getString("packs", "[]");
        if (raw.equals(packsRaw)) return;
        packsRaw = raw;
        packs.clear();
        try {
            final JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                final JSONObject o = a.getJSONObject(i);
                final Pack p = new Pack();
                p.id = o.getLong("id");
                p.title = o.optString("title", "");
                p.shortName = o.optString("short", "");
                p.emoji = o.optBoolean("emoji", false);
                p.owner = o.optLong("owner", 0);
                p.ver = o.optInt("ver", 1);
                final JSONArray ia = o.optJSONArray("items");
                if (ia != null) {
                    for (int k = 0; k < ia.length(); k++) {
                        final JSONObject io = ia.getJSONObject(k);
                        final PackItem it = new PackItem();
                        it.id = io.getLong("id");
                        it.file = io.optString("file", "");
                        it.alt = io.optString("alt", "😀");
                        p.items.add(it);
                    }
                }
                packs.add(p);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void savePacks() {
        try {
            final JSONArray a = new JSONArray();
            for (Pack p : packs) {
                final JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("title", p.title);
                o.put("short", p.shortName);
                o.put("emoji", p.emoji);
                o.put("owner", p.owner);
                o.put("ver", p.ver);
                final JSONArray ia = new JSONArray();
                for (PackItem it : p.items) {
                    final JSONObject io = new JSONObject();
                    io.put("id", it.id);
                    io.put("file", it.file);
                    io.put("alt", it.alt);
                    ia.put(io);
                }
                o.put("items", ia);
                a.put(o);
            }
            final String raw = a.toString();
            world().edit().putString("packs", raw).apply();
            packsRaw = raw;
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static Pack packById(long id) {
        loadPacks();
        for (Pack p : packs) if (p.id == id) return p;
        return null;
    }

    private static Pack packByShort(String sn) {
        loadPacks();
        if (sn == null) return null;
        for (Pack p : packs) if (p.shortName.equalsIgnoreCase(sn)) return p;
        return null;
    }

    private static Pack packOfItem(long itemId) {
        loadPacks();
        for (Pack p : packs) {
            for (PackItem it : p.items) if (it.id == itemId) return p;
        }
        return null;
    }

    private static PackItem itemOf(Pack p, long itemId) {
        for (PackItem it : p.items) if (it.id == itemId) return it;
        return null;
    }

    private static ArrayList<Long> instPacks() {
        final ArrayList<Long> out = new ArrayList<>();
        try {
            final JSONArray a = new JSONArray(prefs().getString("pk_inst", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getLong(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void setInstPacks(ArrayList<Long> l) {
        final JSONArray a = new JSONArray();
        for (long x : l) a.put(x);
        prefs().edit().putString("pk_inst", a.toString()).apply();
    }

    private static long nextStickerId() {
        final long n = world().getLong("stk_counter", 0) + 1;
        world().edit().putLong("stk_counter", n).apply();
        return n;
    }

    private static TLRPC.TL_document packDoc(int account, Pack p, PackItem it) {
        final TLRPC.TL_document d = makeDoc(account, it.id, it.alt, false, it.file);
        for (int i = d.attributes.size() - 1; i >= 0; i--) {
            final TLRPC.DocumentAttribute a = d.attributes.get(i);
            if (a instanceof TLRPC.TL_documentAttributeSticker || a instanceof TLRPC.TL_documentAttributeCustomEmoji) d.attributes.remove(i);
        }
        final TLRPC.TL_inputStickerSetID ss = new TLRPC.TL_inputStickerSetID();
        ss.id = p.id;
        ss.access_hash = 1;
        if (p.emoji) {
            final TLRPC.TL_documentAttributeCustomEmoji ce = new TLRPC.TL_documentAttributeCustomEmoji();
            ce.alt = it.alt;
            ce.stickerset = ss;
            ce.free = true;
            d.attributes.add(ce);
        } else {
            final TLRPC.TL_documentAttributeSticker st = new TLRPC.TL_documentAttributeSticker();
            st.alt = it.alt;
            st.stickerset = ss;
            d.attributes.add(st);
        }
        return d;
    }

    private static TLRPC.TL_stickerSet setObj(Pack p) {
        final TLRPC.TL_stickerSet s = new TLRPC.TL_stickerSet();
        s.id = p.id;
        s.access_hash = 1;
        s.title = p.title;
        s.short_name = p.shortName;
        s.count = p.items.size();
        s.hash = p.ver;
        s.emojis = p.emoji;
        if (instPacks().contains(p.id)) {
            s.flags |= 1;
            s.installed_date = now();
        }
        if (!p.items.isEmpty()) {
            s.thumb_document_id = p.items.get(0).id;
            s.flags |= 1 << 8;
        }
        return s;
    }

    private static TLObject stickerSetOf(int account, Pack p) {
        final TLRPC.TL_messages_stickerSet r = new TLRPC.TL_messages_stickerSet();
        r.set = setObj(p);
        final java.util.LinkedHashMap<String, TLRPC.TL_stickerPack> by = new java.util.LinkedHashMap<>();
        for (PackItem it : p.items) {
            r.documents.add(packDoc(account, p, it));
            TLRPC.TL_stickerPack sp = by.get(it.alt);
            if (sp == null) {
                sp = new TLRPC.TL_stickerPack();
                sp.emoticon = it.alt;
                by.put(it.alt, sp);
            }
            sp.documents.add(it.id);
        }
        r.packs.addAll(by.values());
        return r;
    }

    private static TLObject allStickersOf(boolean emoji, long qhash) {
        loadPacks();
        final TLRPC.TL_messages_allStickers r = new TLRPC.TL_messages_allStickers();
        long h = 7;
        for (long id : instPacks()) {
            final Pack p = packById(id);
            if (p == null || p.emoji != emoji) continue;
            r.sets.add(setObj(p));
            h = h * 31 + p.id + p.ver;
        }
        if (h == 0) h = 1;
        if (qhash != 0 && qhash == h) return new TLRPC.TL_messages_allStickersNotModified();
        r.hash2 = h;
        return r;
    }

    private static TLObject answerStickers(int account, TLObject req) {
        if (req instanceof TLRPC.TL_messages_getStickerSet) {
            final TLRPC.InputStickerSet is = ((TLRPC.TL_messages_getStickerSet) req).stickerset;
            Pack p = null;
            if (is instanceof TLRPC.TL_inputStickerSetShortName) p = packByShort(is.short_name);
            else if (is instanceof TLRPC.TL_inputStickerSetID) p = packById(is.id);
            return p == null ? null : stickerSetOf(account, p);
        }
        if (req instanceof TLRPC.TL_messages_getAllStickers) {
            return allStickersOf(false, ((TLRPC.TL_messages_getAllStickers) req).hash);
        }
        if (req instanceof TLRPC.TL_messages_getEmojiStickers) {
            return allStickersOf(true, ((TLRPC.TL_messages_getEmojiStickers) req).hash);
        }
        if (req instanceof TLRPC.TL_messages_installStickerSet) {
            final TLRPC.InputStickerSet is = ((TLRPC.TL_messages_installStickerSet) req).stickerset;
            Pack p = null;
            if (is instanceof TLRPC.TL_inputStickerSetShortName) p = packByShort(is.short_name);
            else if (is instanceof TLRPC.TL_inputStickerSetID) p = packById(is.id);
            if (p == null) return null;
            final ArrayList<Long> l = instPacks();
            if (!l.contains(p.id)) l.add(0, p.id);
            setInstPacks(l);
            return new TLRPC.TL_messages_stickerSetInstallResultSuccess();
        }
        if (req instanceof TLRPC.TL_messages_uninstallStickerSet) {
            final TLRPC.InputStickerSet is = ((TLRPC.TL_messages_uninstallStickerSet) req).stickerset;
            Pack p = null;
            if (is instanceof TLRPC.TL_inputStickerSetShortName) p = packByShort(is.short_name);
            else if (is instanceof TLRPC.TL_inputStickerSetID) p = packById(is.id);
            if (p == null) return null;
            final ArrayList<Long> l = instPacks();
            l.remove(Long.valueOf(p.id));
            setInstPacks(l);
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    private static TLRPC.TL_user stickersUser() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = STICKERS_ID;
        u.access_hash = 1;
        u.first_name = "Stickers";
        u.username = "stickers";
        u.bot = true;
        u.bot_nochats = true;
        u.bot_info_version = 1;
        u.verified = true;
        u.contact = true;
        u.status = new TLRPC.TL_userStatusRecently();
        fixFlags(u);
        return u;
    }

    private static String stState = "";
    private static String stTitle = "";
    private static boolean stEmoji;
    private static Pack stEdit;
    private static String stFile = "";
    private static final ArrayList<PackItem> stItems = new ArrayList<>();

    private static void stSay(int account, String text) {
        say(account, STICKERS_ID, text, 400);
    }

    private static void stReset() {
        stState = "";
        stTitle = "";
        stEdit = null;
        stFile = "";
        stItems.clear();
    }

    private static void stAddItem(String alt) {
        final PackItem it = new PackItem();
        it.id = 9100000000000L + nextStickerId();
        it.file = stFile;
        it.alt = alt.isEmpty() ? "😀" : alt;
        stItems.add(it);
        stFile = "";
    }

    private static final String ST_HELP = "Я создаю наборы стикеров и эмодзи.\n\n/newpack — новый набор стикеров\n/newemojipack — новый набор эмодзи\n/addsticker короткое_имя — добавить в свой набор\n/mypacks — мои наборы\n/delpack короткое_имя — удалить набор\n/publish — завершить набор\n/cancel — отменить действие\n\nФайлы: .tgs, .webp или .png. Присылайте их как файл (документ).";

    private static void stFinish(int account, Pack p, boolean added) {
        stSay(account, (added ? "Набор обновлён: " : "Готово! Набор создан: ") + "t.me/" + (p.emoji ? "addemoji/" : "addstickers/") + p.shortName + "\nВ наборе: " + p.items.size() + ". Откройте ссылку, чтобы добавить его.");
        stReset();
    }

    private static void stickersCommand(int account, String text) {
        loadPacks();
        final String t = text == null ? "" : text.trim();
        final String low = t.toLowerCase();
        final String arg = t.contains(" ") ? t.substring(t.indexOf(' ') + 1).trim() : "";
        if (low.startsWith("/cancel")) {
            stReset();
            stSay(account, "Действие отменено.");
            return;
        }
        if (low.startsWith("/start") || low.startsWith("/help")) {
            stSay(account, ST_HELP);
            return;
        }
        if (low.startsWith("/newpack") || low.startsWith("/newemojipack")) {
            stReset();
            stEmoji = low.startsWith("/newemojipack");
            stState = "title";
            stSay(account, "Как назвать " + (stEmoji ? "набор эмодзи" : "набор стикеров") + "? Это название увидят пользователи.");
            return;
        }
        if (low.startsWith("/addsticker")) {
            final Pack p = packByShort(arg.replace("@", ""));
            if (p == null || p.owner != selfId()) {
                stSay(account, "Такого набора у вас нет. Пример: /addsticker my_pack");
                return;
            }
            stReset();
            stEdit = p;
            stEmoji = p.emoji;
            stState = "files";
            stSay(account, "Пришлите файл (.tgs, .webp, .png). Закончите командой /publish.");
            return;
        }
        if (low.startsWith("/mypacks")) {
            final StringBuilder sb = new StringBuilder();
            for (Pack p : packs) {
                if (p.owner == selfId()) sb.append(p.emoji ? "😀 " : "🖼 ").append(p.title).append(" — t.me/").append(p.emoji ? "addemoji/" : "addstickers/").append(p.shortName).append(" (").append(p.items.size()).append(")\n");
            }
            stSay(account, sb.length() == 0 ? "У вас пока нет наборов. /newpack" : sb.toString().trim());
            return;
        }
        if (low.startsWith("/delpack")) {
            final Pack p = packByShort(arg.replace("@", ""));
            if (p == null || p.owner != selfId()) {
                stSay(account, "Такого набора у вас нет.");
                return;
            }
            packs.remove(p);
            savePacks();
            final ArrayList<Long> l = instPacks();
            l.remove(Long.valueOf(p.id));
            setInstPacks(l);
            stSay(account, "Набор «" + p.title + "» удалён.");
            return;
        }
        if (low.startsWith("/publish")) {
            if (!stState.equals("files") || (stItems.isEmpty() && stEdit == null) || (stEdit == null && stItems.isEmpty())) {
                stSay(account, "Сначала добавьте хотя бы один файл.");
                return;
            }
            if (stEdit != null) {
                if (stItems.isEmpty()) {
                    stSay(account, "Новых файлов нет. Пришлите файл или /cancel.");
                    return;
                }
                stEdit.items.addAll(stItems);
                stEdit.ver++;
                savePacks();
                stFinish(account, stEdit, true);
                return;
            }
            stState = "short";
            stSay(account, "Придумайте короткое имя для ссылки: латиница, цифры и _ (3–32 символа).");
            return;
        }
        if (low.startsWith("/skip") && stState.equals("emoji")) {
            stAddItem("😀");
            stState = "files";
            stSay(account, "Добавлено (" + stItems.size() + "). Пришлите ещё файл или /publish.");
            return;
        }
        if (t.startsWith("/")) {
            stSay(account, "Не понимаю. /help");
            return;
        }
        if (stState.equals("title")) {
            if (t.isEmpty()) return;
            stTitle = t;
            stState = "files";
            stSay(account, "Отлично. Теперь присылайте файлы (.tgs, .webp, .png) по одному. Когда закончите — /publish.");
        } else if (stState.equals("emoji")) {
            stAddItem(t.split("\\s+")[0]);
            stState = "files";
            stSay(account, "Добавлено (" + stItems.size() + "). Пришлите ещё файл или /publish.");
        } else if (stState.equals("short")) {
            if (!t.matches("[A-Za-z0-9_]{3,32}")) {
                stSay(account, "Недопустимое имя. Нужны латинские буквы, цифры и _ (3–32 символа).");
                return;
            }
            if (packByShort(t) != null) {
                stSay(account, "Это имя уже занято. Попробуйте другое.");
                return;
            }
            final Pack p = new Pack();
            p.id = 9200000000000L + nextStickerId();
            p.title = stTitle;
            p.shortName = t;
            p.emoji = stEmoji;
            p.owner = selfId();
            p.items.addAll(stItems);
            packs.add(p);
            savePacks();
            final ArrayList<Long> l = instPacks();
            l.add(0, p.id);
            setInstPacks(l);
            stFinish(account, p, false);
        } else {
            stSay(account, "Не понимаю. Напишите /help.");
        }
    }

    private static void stickersFile(int account, File f, String name) {
        final String lower = name == null ? "" : name.toLowerCase();
        if (!stState.equals("files")) {
            stSay(account, "Файл получен, но я сейчас ничего не жду. Начните с /newpack или /newemojipack.");
            return;
        }
        if (!(lower.endsWith(".tgs") || lower.endsWith(".png") || lower.endsWith(".webp"))) {
            stSay(account, "Нужен .tgs, .webp или .png.");
            return;
        }
        stFile = copyKeep(f, "stk_" + nextStickerId(), lower);
        if (stFile.isEmpty()) {
            stSay(account, "Не удалось сохранить файл.");
            return;
        }
        stState = "emoji";
        stSay(account, "Пришлите эмодзи, которое соответствует этому " + (stEmoji ? "эмодзи" : "стикеру") + " (или /skip).");
    }

    private static String fatherState = "";
    private static String fatherName = "";

    private static String randomToken(long id) {
        final String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";
        final StringBuilder sb = new StringBuilder(id + ":");
        for (int i = 0; i < 35; i++) sb.append(abc.charAt(random.nextInt(abc.length())));
        return sb.toString();
    }

    private static Person botArg(String a) {
        final String u = a.replace("@", "").trim();
        final Person p = personByUsername(u);
        return p != null && p.bot ? p : null;
    }

    private static void fatherCommand(int account, String text) {
        final String t = text == null ? "" : text.trim();
        if (!fatherState.isEmpty() && !t.startsWith("/")) {
            if (fatherState.equals("name")) {
                fatherName = t;
                fatherState = "username";
                say(account, FATHER_ID, "Отлично. Теперь выберите username для бота. Он должен заканчиваться на bot, например TetrisBot или tetris_bot.", 500);
            } else {
                final String un = t.replace("@", "");
                if (!un.toLowerCase().endsWith("bot") || !un.matches("[A-Za-z0-9_]{5,32}")) {
                    say(account, FATHER_ID, "Недопустимый username. Нужны латинские буквы, цифры, _ и окончание bot (5–32 символа).", 500);
                } else if (personByUsername(un) != null || un.equalsIgnoreCase("GiftStudioBot") || un.equalsIgnoreCase("BotFather")) {
                    say(account, FATHER_ID, "Этот username уже занят. Попробуйте другой.", 500);
                } else {
                    final Person p = new Person();
                    p.id = newPersonId();
                    p.first = fatherName;
                    p.username = un;
                    p.bot = true;
                    p.about = "Бот, созданный в локальном BotFather.";
                    persons.add(p);
                    savePersons();
                    fatherState = "";
                    say(account, FATHER_ID, "Готово! Поздравляю с новым ботом. Вы найдёте его по адресу t.me/" + un + ".\n\nТокен для доступа к HTTP API:\n" + randomToken(p.id)
                            + "\n\nНастроить ответы бота: /setreply @" + un + " | текст", 700);
                }
            }
            return;
        }
        final String[] parts = t.split("\\s+", 2);
        final String cmd = parts[0].toLowerCase();
        final String arg = parts.length > 1 ? parts[1].trim() : "";
        switch (cmd) {
            case "/start":
            case "/help":
                say(account, FATHER_ID, "Я помогаю создавать и настраивать ботов.\n\n/newbot — создать нового бота\n/mybots — список ваших ботов\n/setname @бот | имя\n/setdescription @бот | описание\n/setreply @бот | ответ на любое сообщение\n/deletebot @бот\n/cancel — отменить действие", 400);
                break;
            case "/newbot":
                fatherState = "name";
                say(account, FATHER_ID, "Хорошо, создаём нового бота. Как его назвать? Это имя увидят в чатах и контактах.", 400);
                break;
            case "/cancel":
                fatherState = "";
                say(account, FATHER_ID, "Действие отменено.", 300);
                break;
            case "/mybots": {
                final StringBuilder sb = new StringBuilder();
                for (Person p : persons) {
                    if (p.bot) sb.append("@").append(p.username).append(" — ").append(p.first).append('\n');
                }
                say(account, FATHER_ID, sb.length() == 0 ? "У вас пока нет ботов. Создайте первого: /newbot" : "Ваши боты:\n" + sb, 400);
                break;
            }
            case "/deletebot": {
                final Person p = botArg(arg);
                if (p == null) {
                    say(account, FATHER_ID, "Бот не найден. Пример: /deletebot @MyBot", 300);
                } else {
                    persons.remove(p);
                    savePersons();
                    say(account, FATHER_ID, "Бот @" + p.username + " удалён.", 300);
                }
                break;
            }
            case "/setname":
            case "/setdescription":
            case "/setreply": {
                final String[] a = arg.split("\\|", 2);
                final Person p = botArg(a[0]);
                if (p == null || a.length < 2 || a[1].trim().isEmpty()) {
                    say(account, FATHER_ID, "Использование: " + cmd + " @бот | текст", 300);
                    break;
                }
                final String v = a[1].trim();
                if (cmd.equals("/setname")) p.first = v;
                else if (cmd.equals("/setdescription")) p.about = v;
                else p.reply = v;
                savePersons();
                say(account, FATHER_ID, "Готово, настройки @" + p.username + " обновлены.", 300);
                break;
            }
            default:
                say(account, FATHER_ID, "Не понимаю. Напишите /help.", 300);
        }
    }

    private static void personReply(int account, Person p, String text) {
        if (!p.bot) {
            return;
        }
        String r = p.reply;
        if (r.isEmpty()) {
            r = text != null && text.startsWith("/start") ? "Привет! Я " + p.first + ". " + p.about : "Я пока ничего не умею: ответ настраивается в @BotFather (/setreply) или в Gift Studio.";
        }
        say(account, p.id, r, 600);
    }

    // ---------------------------------------------------------------- gift service messages (saved messages etc.)

    private static Rec prepaidRec(String hash) {
        if (hash == null || !hash.startsWith("pu")) return null;
        try {
            final long uid = Long.parseLong(hash.substring(2));
            Rec found = null;
            for (Rec x : records) {
                if (x.mid == uid && "sgift".equals(x.mkind)) found = x;
            }
            return found;
        } catch (Exception e) {
            return null;
        }
    }

    private static MyGift myGiftByUid(long uid) {
        for (MyGift m : myGifts) {
            if (m.uid == uid) return m;
        }
        return null;
    }

    private static TLRPC.Message buildGift(Rec r, boolean unread) {
        final Def d = defById(Long.parseLong(r.mname));
        if (d == null) {
            return null;
        }
        MyGift mg = myGiftByUid(r.mid);
        final boolean uniq = r.mkind.equals("ugift");
        if (mg == null) {
            mg = new MyGift();
            mg.uid = r.mid;
            mg.def = d.id;
            mg.num = Math.max(1, d.sold);
            mg.unique = uniq;
            mg.date = r.date;
        }
        final long fromId = r.out ? selfId() : r.peer;
        final boolean hid = "h".equals(r.mpath);
        final boolean upgradedOld = !uniq && mg.unique;
        final TLRPC.TL_textWithEntities cm;
        if (r.mmime != null && !r.mmime.isEmpty()) {
            cm = new TLRPC.TL_textWithEntities();
            cm.text = r.mmime;
        } else {
            cm = null;
        }
        final TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = r.id;
        m.date = r.date;
        m.out = r.out;
        m.unread = unread;
        m.flags = 256 | (r.out ? 2 : 0);
        m.from_id = peer(fromId);
        m.peer_id = peer(r.peer);
        m.dialog_id = r.peer;
        if (uniq) {
            final TLRPC.TL_messageActionStarGiftUnique a = new TLRPC.TL_messageActionStarGiftUnique();
            a.gift = uniqueOf(acc(), d, mg);
            a.upgrade = true;
            a.saved = true;
            long gifter = selfId();
            for (Rec x : records) {
                if (x.mid == mg.uid && "sgift".equals(x.mkind)) {
                    gifter = x.out ? selfId() : x.peer;
                }
            }
            if (!mg.hidden) a.from_id = peer(gifter);
            a.saved_id = mg.uid;
            m.action = a;
        } else {
            final TLRPC.TL_messageActionStarGift a = new TLRPC.TL_messageActionStarGift();
            a.gift = starGiftOf(acc(), d);
            if (r.mh == 1) {
                final MyGift pm = myGiftByUid(r.mid);
                if (pm != null && pm.paid > 0) ((TL_stars.TL_starGift) a.gift).stars = pm.paid;
            }
            a.saved = true;
            a.from_id = peer(fromId);
            a.convert_stars = Math.max(1, d.price * 8 / 10);
            a.flags = (1 << 4);
            if (!hid) {
                a.flags |= (1 << 11);
            } else {
                a.name_hidden = true;
            }
            if (cm != null) {
                a.message = cm;
                a.flags |= (1 << 1);
            }
            a.upgraded = upgradedOld;
            if (r.mh == 1) {
                a.auction_acquired = true;
                a.gift_num = r.mw;
            }
            if (d.upgrade > 0 && !upgradedOld) {
                a.can_upgrade = true;
                final long pre = prepaidOf(r.mid);
                if (pre > 0) {
                    a.upgrade_stars = pre;
                    a.flags |= (1 << 8);
                } else if (r.out && r.peer > 0 && r.peer != selfId()) {
                    a.prepaid_upgrade_hash = "pu" + r.mid;
                    a.flags |= (1 << 14);
                }
            }
            if (r.peer < 0) {
                a.peer = peer(r.peer);
                a.saved_id = r.mid;
                a.flags |= (1 << 12);
            }
            m.action = a;
        }
        return m;
    }

    private static void giftMessage(int account, long peerId, boolean out, MyGift m, Def d) {
        final Rec r = add(peerId, out, "");
        r.mkind = m.unique ? "ugift" : "sgift";
        r.mid = m.uid;
        r.mname = String.valueOf(d.id);
        r.mmime = m.comment == null ? "" : m.comment;
        r.mpath = m.hidden ? "h" : "";
        save();
        post(account, () -> deliver(account, r, !out), 400);
    }

    public static boolean wasLoggedIn(int account) {
        if (!ENABLED) return false;
        final long id = slotId(account);
        return id >= 0 && prefsOf(id).getBoolean("logged_in", false);
    }

    /** Rebuilds the logged-in user when the saved session could not be restored after a restart. */
    public static TLRPC.User restoreUser(int account) {
        if (!wasLoggedIn(account)) {
            return null;
        }
        enter(account);
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = selfId();
        u.access_hash = 1;
        u.self = true;
        applyPrefs(u);
        u.status = new TLRPC.TL_userStatusOnline();
        fixFlags(u);
        return u;
    }

    private static TLRPC.User findByUsername(String un) {
        if (un == null) return null;
        final String u = un.replace("@", "");
        if (u.equalsIgnoreCase("GiftStudioBot")) return bot();
        if (u.equalsIgnoreCase("BotFather")) return fatherUser();
        if (u.equalsIgnoreCase("stickers")) return stickersUser();
        if (u.equalsIgnoreCase("BFragment")) return fragmentUser();
        final Person p = personByUsername(u);
        if (p != null) return personUser(p);
        for (long pid : allProfiles()) {
            if (pid != selfId() && prefsOf(pid).getString("username", "").equalsIgnoreCase(u)) return localUser(pid);
        }
        final String mine = prefs().getString("username", "");
        if (!mine.isEmpty() && mine.equalsIgnoreCase(u)) return self(acc());
        for (String c : collUsernames()) {
            if (c.equalsIgnoreCase(u)) return self(acc());
        }
        return null;
    }

    private static org.telegram.tgnet.tl.TL_bots.TL_botInfo plainBotInfo(long uid, String desc) {
        final org.telegram.tgnet.tl.TL_bots.TL_botInfo bi = new org.telegram.tgnet.tl.TL_bots.TL_botInfo();
        bi.user_id = uid;
        bi.description = desc;
        final String[][] cmds = uid == FATHER_ID
                ? new String[][]{{"newbot", "Создать бота"}, {"mybots", "Мои боты"}, {"setname", "Сменить имя"}, {"setdescription", "Описание"}, {"setreply", "Ответ бота"}, {"deletebot", "Удалить бота"}}
                : uid == FRAGMENT_ID
                ? new String[][]{{"usernames", "Мои username"}, {"market", "Витрина"}, {"offers", "Офферы"}, {"sell", "Выставить на продажу"}, {"buy", "Купить"}, {"offer", "Сделать оффер"}, {"transfer", "Передать"}, {"balance", "Баланс"}}
                : uid == STICKERS_ID
                ? new String[][]{{"newpack", "Новый набор стикеров"}, {"newemojipack", "Новый набор эмодзи"}, {"addsticker", "Добавить в набор"}, {"mypacks", "Мои наборы"}, {"delpack", "Удалить набор"}}
                : new String[][]{{"start", "Начать"}};
        for (String[] c : cmds) {
            final TLRPC.TL_botCommand bc = new TLRPC.TL_botCommand();
            bc.command = c[0];
            bc.description = c[1];
            bi.commands.add(bc);
        }
        bi.flags = 1 | 2 | 4;
        if (uid == STICKERS_ID || uid == FRAGMENT_ID) {
            org.telegram.tgnet.tl.TL_bots.TL_botMenuButton button = new org.telegram.tgnet.tl.TL_bots.TL_botMenuButton();
            button.text = uid == STICKERS_ID ? "Стикеры" : "Рынок";
            button.url = ButterGramStudio.origin(uid) + "/";
            bi.menu_button = button;
            bi.flags |= 8;
        }
        return bi;
    }

    private static JSONArray peopleJson() throws Exception {
        final JSONArray a = new JSONArray();
        for (Person p : persons) {
            final JSONObject j = new JSONObject();
            j.put("id", p.id);
            j.put("first", p.first);
            j.put("last", p.last);
            j.put("username", p.username);
            j.put("about", p.about);
            j.put("reply", p.reply);
            j.put("bot", p.bot);
            j.put("verified", p.verified);
            j.put("premium", p.premium);
            j.put("ava", avaId(p.id) != 0);
            a.put(j);
        }
        return a;
    }

    private static String apiPeople(int account, String path, JSONObject in) throws Exception {
        switch (path) {
            case "/api/person/save": {
                Person p = in.optLong("id", 0) != 0 ? personById(in.getLong("id")) : null;
                if (p == null) {
                    p = new Person();
                    p.id = newPersonId();
                    persons.add(p);
                }
                p.first = in.optString("first", p.first).trim();
                if (p.first.isEmpty()) p.first = "User";
                p.last = in.optString("last", p.last).trim();
                p.username = in.optString("username", p.username).replace("@", "").trim();
                p.about = in.optString("about", p.about);
                p.reply = in.optString("reply", p.reply);
                p.bot = in.optBoolean("bot", p.bot);
                p.verified = in.optBoolean("verified", p.verified);
                p.premium = in.optBoolean("premium", p.premium);
                savePersons();
                return "{\"ok\":true,\"id\":" + p.id + "}";
            }
            case "/api/person/delete": {
                final Person p = personById(in.getLong("id"));
                if (p != null) {
                    persons.remove(p);
                    savePersons();
                }
                return "{\"ok\":true}";
            }
            case "/api/person/say": {
                final Person p = personById(in.getLong("id"));
                final String text = in.optString("text", "");
                if (p == null || text.isEmpty()) return "{\"ok\":false,\"error\":\"bad request\"}";
                say(account, p.id, text, 100);
                return "{\"ok\":true}";
            }
            case "/api/person/gift": {
                final Person p = personById(in.getLong("id"));
                final Def d = defById(in.getLong("def"));
                if (p == null || d == null) return "{\"ok\":false,\"error\":\"bad request\"}";
                final boolean unique = in.optBoolean("unique", false);
                d.sold++;
                saveDefs();
                addMyGift(account, d, unique, unique, p.id, in.optString("comment", ""), in.optBoolean("hidden", false));
                refreshShop(account);
                return "{\"ok\":true}";
            }
            default:
                return null;
        }
    }

    private static void businessProfile(TLRPC.UserFull f, long uid) {
        SharedPreferences sp = prefsOf(uid);
        for (int bit = 0; bit <= 4; bit++) {
            if ((bit == 2 || bit == 3) && uid != selfId()) continue;
            String value = sp.getString("biz:" + bit, "");
            if (value.isEmpty()) continue;
            SerializedData in = unpack(value);
            int type = in.readInt32(true);
            switch (bit) {
                case 0:
                    f.business_work_hours =
                            TL_account.TL_businessWorkHours.TLdeserialize(in, type, true);
                    break;
                case 1:
                    f.business_location = TLRPC.TL_businessLocation.TLdeserialize(in, type, true);
                    break;
                case 2:
                    f.business_greeting_message =
                            TL_account.TL_businessGreetingMessage.TLdeserialize(in, type, true);
                    break;
                case 3:
                    f.business_away_message =
                            TL_account.TL_businessAwayMessage.TLdeserialize(in, type, true);
                    break;
                case 4:
                    f.business_intro = TL_account.TL_businessIntro.TLdeserialize(in, type, true);
                    break;
            }
            f.flags2 |= 1 << bit;
        }
    }

    private static TL_account.TL_businessRecipients recipients(
            TL_account.TL_inputBusinessRecipients src) {
        TL_account.TL_businessRecipients r = new TL_account.TL_businessRecipients();
        r.contacts = src.contacts;
        r.non_contacts = src.non_contacts;
        r.existing_chats = src.existing_chats;
        r.new_chats = src.new_chats;
        r.exclude_selected = src.exclude_selected;
        for (TLRPC.InputUser u : src.users) r.users.add(u.user_id);
        if (!r.users.isEmpty()) r.flags |= 16;
        return r;
    }

    private static boolean accepts(TL_account.TL_businessRecipients r, long pid, boolean first) {
        if (r.users.contains(pid)) return !r.exclude_selected;
        return r.contacts
                || (first ? r.new_chats : r.existing_chats)
                || r.exclude_selected && !r.non_contacts && !r.existing_chats && !r.new_chats;
    }

    private static boolean awayNow(
            TL_account.TL_businessAwayMessage a, TL_account.TL_businessWorkHours hours) {
        if (a.offline_only && slotId(acc()) == selfId()) return false;
        if (a.schedule instanceof TL_account.TL_businessAwayMessageScheduleCustom) {
            TL_account.TL_businessAwayMessageScheduleCustom c =
                    (TL_account.TL_businessAwayMessageScheduleCustom) a.schedule;
            return now() >= c.start_date && now() < c.end_date;
        }
        if (a.schedule instanceof TL_account.TL_businessAwayMessageScheduleOutsideWorkHours) {
            if (hours == null) return false;
            java.util.Calendar cal =
                    java.util.Calendar.getInstance(
                            java.util.TimeZone.getTimeZone(hours.timezone_id));
            int minute =
                    (cal.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7 * 1440
                            + cal.get(java.util.Calendar.HOUR_OF_DAY) * 60
                            + cal.get(java.util.Calendar.MINUTE);
            for (TL_account.TL_businessWeeklyOpen w : hours.weekly_open)
                if (minute >= w.start_minute && minute < w.end_minute
                        || minute + 10080 >= w.start_minute && minute + 10080 < w.end_minute)
                    return false;
            return true;
        }
        return true;
    }

    private static void autoRespond(int slot, long sender, Rec incoming) {
        TLRPC.TL_userFull f = new TLRPC.TL_userFull();
        businessProfile(f, selfId());
        int prior = 0, shortcut = 0;
        for (Rec r : records)
            if (r != incoming && r.peer == sender) prior = Math.max(prior, r.date);
        TL_account.TL_businessAwayMessage away = f.business_away_message;
        TL_account.TL_businessGreetingMessage hello = f.business_greeting_message;
        if (away != null
                && accepts(away.recipients, sender, prior == 0)
                && awayNow(away, f.business_work_hours)
                && now() - prefs().getInt("away:" + sender, 0) >= 86400) {
            shortcut = away.shortcut_id;
            prefs().edit().putInt("away:" + sender, now()).apply();
        } else if (hello != null
                && accepts(hello.recipients, sender, prior == 0)
                && (prior == 0 || now() - prior >= Math.max(1, hello.no_activity_days) * 86400))
            shortcut = hello.shortcut_id;
        if (shortcut == 0) return;
        JSONObject row = data("quick:" + selfId()).optJSONObject("" + shortcut);
        if (row == null) return;
        JSONArray lines = row.optJSONArray("lines");
        for (int i = 0; i < lines.length(); i++) {
            Rec r = add(sender, true, lines.optJSONObject(i).optString("text"));
            r.automatic = true;
            deliver(slot, r, false);
            crossSend(slot, r);
        }
    }

    private static TLRPC.TL_quickReply shortcut(int id, JSONObject row) throws Exception {
        TLRPC.TL_quickReply r = new TLRPC.TL_quickReply();
        r.shortcut_id = id;
        r.shortcut = row.getString("name");
        JSONArray lines = row.getJSONArray("lines");
        r.count = lines.length();
        r.top_message = lines.getJSONObject(0).getInt("id");
        return r;
    }

    private static TLRPC.Message template(int id, JSONObject line) throws Exception {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.out = true;
        m.flags = 2 | 256 | (1 << 30);
        m.quick_reply_shortcut_id = id;
        m.id = line.getInt("id");
        m.date = line.getInt("date");
        m.peer_id = m.from_id = peer(selfId());
        m.dialog_id = selfId();
        m.message = line.getString("text");
        return m;
    }

    private static TLObject quickReplies(int account, TLObject req) throws Exception {
        String key = "quick:" + selfId();
        JSONObject rows = data(key);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        if (req instanceof TLRPC.TL_messages_getQuickReplies) {
            TLRPC.TL_messages_quickReplies list = new TLRPC.TL_messages_quickReplies();
            for (java.util.Iterator<String> it = rows.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject row = rows.getJSONObject(k);
                int id = Integer.parseInt(k);
                list.quick_replies.add(shortcut(id, row));
                list.messages.add(template(id, row.getJSONArray("lines").getJSONObject(0)));
            }
            addUsers(list.users, account);
            return list;
        }
        if (req instanceof TLRPC.TL_messages_getQuickReplyMessages) {
            TLRPC.TL_messages_getQuickReplyMessages q =
                    (TLRPC.TL_messages_getQuickReplyMessages) req;
            TLRPC.TL_messages_messages r = new TLRPC.TL_messages_messages();
            JSONObject row = rows.optJSONObject("" + q.shortcut_id);
            if (row != null) {
                JSONArray lines = row.getJSONArray("lines");
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject line = lines.getJSONObject(i);
                    if (q.id == null || q.id.isEmpty() || q.id.contains(line.getInt("id")))
                        r.messages.add(template(q.shortcut_id, line));
                }
            }
            r.count = r.messages.size();
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage q = (TLRPC.TL_messages_sendMessage) req;
            TLRPC.InputQuickReplyShortcut input = q.quick_reply_shortcut;
            if (input == null) return null;
            int id;
            if (input instanceof TLRPC.TL_inputQuickReplyShortcutId)
                id = ((TLRPC.TL_inputQuickReplyShortcutId) input).shortcut_id;
            else {
                String name = ((TLRPC.TL_inputQuickReplyShortcut) input).shortcut;
                id = 0;
                for (java.util.Iterator<String> it = rows.keys(); it.hasNext(); ) {
                    String k = it.next();
                    if (name.equalsIgnoreCase(rows.getJSONObject(k).getString("name")))
                        id = Integer.parseInt(k);
                }
                if (id == 0) {
                    id = nextId();
                    rows.put(
                            "" + id,
                            new JSONObject().put("name", name).put("lines", new JSONArray()));
                }
            }
            JSONObject row = rows.getJSONObject("" + id);
            JSONObject line =
                    new JSONObject().put("id", nextId()).put("text", q.message).put("date", now());
            row.getJSONArray("lines").put(line);
            storeData(key, rows);
            TL_update.TL_updateMessageID mapping = new TL_update.TL_updateMessageID();
            mapping.id = line.getInt("id");
            mapping.random_id = q.random_id;
            updates.updates.add(mapping);
            TL_update.TL_updateNewQuickReply add = new TL_update.TL_updateNewQuickReply();
            add.quick_reply = shortcut(id, row);
            updates.updates.add(add);
            TL_update.TL_updateQuickReplyMessage u = new TL_update.TL_updateQuickReplyMessage();
            u.message = template(id, line);
            updates.updates.add(u);
            return updates;
        }
        if (req instanceof TLRPC.TL_messages_sendQuickReplyMessages) {
            TLRPC.TL_messages_sendQuickReplyMessages q =
                    (TLRPC.TL_messages_sendQuickReplyMessages) req;
            long pid = toId(q.peer);
            if (!isOtherProfile(pid)) throw failure("PEER_ID_INVALID");
            JSONArray lines = rows.getJSONObject("" + q.shortcut_id).getJSONArray("lines");
            for (int i = 0; i < lines.length(); i++) {
                JSONObject line = lines.getJSONObject(i);
                int idx = q.id.indexOf(line.getInt("id"));
                if (idx < 0 && !q.id.isEmpty()) continue;
                Rec r = add(pid, true, line.getString("text"));
                if (idx < 0) idx = i;
                if (idx < q.random_id.size()) {
                    TL_update.TL_updateMessageID ref = new TL_update.TL_updateMessageID();
                    ref.random_id = q.random_id.get(idx);
                    ref.id = r.id;
                    updates.updates.add(ref);
                }
                TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
                u.message = build(r, false);
                updates.updates.add(u);
                crossSend(account, r);
            }
            addUsers(updates.users, account);
            return updates;
        }
        if (req instanceof TLRPC.TL_messages_deleteQuickReplyShortcut)
            rows.remove("" + ((TLRPC.TL_messages_deleteQuickReplyShortcut) req).shortcut_id);
        else if (req instanceof TLRPC.TL_messages_deleteQuickReplyMessages) {
            TLRPC.TL_messages_deleteQuickReplyMessages q =
                    (TLRPC.TL_messages_deleteQuickReplyMessages) req;
            JSONArray lines = rows.getJSONObject("" + q.shortcut_id).getJSONArray("lines");
            for (int i = lines.length() - 1; i >= 0; i--)
                if (q.id.contains(lines.getJSONObject(i).getInt("id"))) lines.remove(i);
            if (lines.length() == 0) rows.remove("" + q.shortcut_id);
        } else if (req instanceof TLRPC.TL_messages_editQuickReplyShortcut) {
            TLRPC.TL_messages_editQuickReplyShortcut q =
                    (TLRPC.TL_messages_editQuickReplyShortcut) req;
            rows.getJSONObject("" + q.shortcut_id).put("name", q.shortcut);
            storeData(key, rows);
            return new TLRPC.TL_boolTrue();
        } else if (req instanceof TLRPC.TL_messages_checkQuickReplyShortcut) {
            String name = ((TLRPC.TL_messages_checkQuickReplyShortcut) req).shortcut;
            for (java.util.Iterator<String> it = rows.keys(); it.hasNext(); )
                if (rows.getJSONObject(it.next()).getString("name").equalsIgnoreCase(name))
                    throw failure("SHORTCUT_NAME_OCCUPIED");
            return new TLRPC.TL_boolTrue();
        } else return null;
        storeData(key, rows);
        return updates;
    }

    private static TLObject business(int account, TLObject req) throws Exception {
        if (req instanceof TLRPC.TL_help_getTimezonesList) {
            TLRPC.TL_help_timezonesList list = new TLRPC.TL_help_timezonesList();
            for (String id : java.util.TimeZone.getAvailableIDs())
                if (id.contains("/") || id.equals("UTC")) {
                    TLRPC.TL_timezone z = new TLRPC.TL_timezone();
                    z.id = id;
                    z.name = id.replace('_', ' ');
                    z.utc_offset =
                            java.util.TimeZone.getTimeZone(id).getOffset(System.currentTimeMillis())
                                    / 1000;
                    list.timezones.add(z);
                }
            return list;
        }
        int bit;
        TLObject value = null;
        if (req instanceof TL_account.updateBusinessWorkHours) {
            bit = 0;
            value = ((TL_account.updateBusinessWorkHours) req).business_work_hours;
        } else if (req instanceof TL_account.updateBusinessLocation) {
            bit = 1;
            TL_account.updateBusinessLocation q = (TL_account.updateBusinessLocation) req;
            if (q.address != null && !q.address.isEmpty()) {
                TLRPC.TL_businessLocation l = new TLRPC.TL_businessLocation();
                l.address = q.address;
                if (q.geo_point != null) {
                    l.flags = 1;
                    l.geo_point = new TLRPC.TL_geoPoint();
                    l.geo_point.lat = q.geo_point.lat;
                    l.geo_point._long = q.geo_point._long;
                }
                value = l;
            }
        } else if (req instanceof TL_account.updateBusinessGreetingMessage) {
            bit = 2;
            TL_account.TL_inputBusinessGreetingMessage q =
                    ((TL_account.updateBusinessGreetingMessage) req).message;
            if (q != null) {
                TL_account.TL_businessGreetingMessage g =
                        new TL_account.TL_businessGreetingMessage();
                g.shortcut_id = q.shortcut_id;
                g.no_activity_days = q.no_activity_days;
                g.recipients = recipients(q.recipients);
                value = g;
            }
        } else if (req instanceof TL_account.updateBusinessAwayMessage) {
            bit = 3;
            TL_account.TL_inputBusinessAwayMessage q =
                    ((TL_account.updateBusinessAwayMessage) req).message;
            if (q != null) {
                TL_account.TL_businessAwayMessage a = new TL_account.TL_businessAwayMessage();
                a.offline_only = q.offline_only;
                a.schedule = q.schedule;
                a.shortcut_id = q.shortcut_id;
                a.recipients = recipients(q.recipients);
                value = a;
            }
        } else if (req instanceof TL_account.updateBusinessIntro) {
            bit = 4;
            TL_account.TL_inputBusinessIntro q = ((TL_account.updateBusinessIntro) req).intro;
            if (q != null) {
                TL_account.TL_businessIntro i = new TL_account.TL_businessIntro();
                i.title = q.title == null ? "" : q.title;
                i.description = q.description == null ? "" : q.description;
                if (q.sticker != null) {
                    loadPacks();
                    Pack p = packOfItem(q.sticker.id);
                    if (p != null) {
                        i.sticker = packDoc(account, p, itemOf(p, q.sticker.id));
                        i.flags = 1;
                    }
                }
                value = i;
            }
        } else {
            if (req instanceof TLRPC.TL_messages_sendMessage
                    && ((TLRPC.TL_messages_sendMessage) req).quick_reply_shortcut == null)
                return null;
            return req.getClass().getSimpleName().contains("QuickRepl")
                            || req instanceof TLRPC.TL_messages_sendMessage
                    ? quickReplies(account, req)
                    : null;
        }
        prefs().edit().putString("biz:" + bit, packTL(value)).apply();
        return new TLRPC.TL_boolTrue();
    }

    private static int nextSharedId() {
        int n = world().getInt("sharedMid", 1);
        for (long pid : allProfiles()) n = Math.max(n, prefsOf(pid).getInt("mid", 0));
        world().edit().putInt("sharedMid", ++n).apply();
        prefs().edit().putInt("mid", n).apply();
        return n;
    }

    private static boolean forum(long id) {
        return world().getBoolean("forum:" + id, false);
    }

    private static long linked(long id) {
        return world().getLong("link:" + id, 0);
    }

    private static Chat memberChat(long id, boolean admin) {
        Chat c = chatById(id);
        if (c == null || !sees(c, selfId())) throw failure("CHANNEL_PRIVATE");
        if (admin && !isAdmin(c, selfId())) throw failure("CHAT_ADMIN_REQUIRED");
        return c;
    }

    private static TLRPC.TL_chatBannedRights restrictions(long id, long user) {
        String encoded = world().getString("ban:" + id + ":" + user, "");
        if (!encoded.isEmpty()) {
            SerializedData in = unpack(encoded);
            TLRPC.TL_chatBannedRights rights =
                    TLRPC.TL_chatBannedRights.TLdeserialize(in, in.readInt32(true), true);
            if (rights.until_date == 0 || rights.until_date > now()) return rights;
        }
        return new TLRPC.TL_chatBannedRights();
    }

    private static int rootId(long dialog, TLRPC.InputReplyTo reply) {
        if (reply == null) return 0;
        if (reply.top_msg_id != 0) return reply.top_msg_id;
        Rec parent = localMessage(dialog, reply.reply_to_msg_id);
        return parent != null && parent.topic != 0 ? parent.topic : reply.reply_to_msg_id;
    }

    private static void validatePost(
            long dialog, TLRPC.InputReplyTo reply, TLRPC.InputMedia media) {
        if (dialog >= 0) return;
        Chat c = memberChat(-dialog, false);
        if (isAdmin(c, selfId())) return;
        int thread = rootId(dialog, reply);
        if (forum(c.id)) {
            JSONObject t = topics(c).optJSONObject("" + Math.max(1, thread));
            if (t != null && t.optBoolean("closed")) throw failure("TOPIC_CLOSED");
        }
        int delay = world().getInt("slow:" + c.id, 0);
        int wait = prefs().getInt("sent:" + c.id, 0) + delay - now();
        if (wait > 0) throw failure("SLOWMODE_WAIT_" + wait);
        for (long who : new long[] {0, selfId()}) {
            TLRPC.TL_chatBannedRights b = restrictions(c.id, who);
            boolean block = b.view_messages || b.send_messages;
            if (media == null) block |= b.send_plain;
            else if (media instanceof TLRPC.TL_inputMediaPoll) block |= b.send_polls;
            else {
                block |= b.send_media;
                boolean doc = true;
                if (media instanceof TLRPC.TL_inputMediaUploadedPhoto) {
                    block |= b.send_photos;
                    doc = false;
                }
                if (media instanceof TLRPC.TL_inputMediaDocument) {
                    block |= b.send_stickers;
                    doc = false;
                }
                for (TLRPC.DocumentAttribute a : media.attributes) {
                    if (a instanceof TLRPC.TL_documentAttributeVideo) {
                        block |= a.round_message ? b.send_roundvideos : b.send_videos;
                        doc = false;
                    }
                    if (a instanceof TLRPC.TL_documentAttributeAudio) {
                        block |= a.voice ? b.send_voices : b.send_audios;
                        doc = false;
                    }
                }
                if (doc) block |= b.send_docs;
            }
            if (block) throw failure("CHAT_WRITE_FORBIDDEN");
        }
    }

    private static void setThread(Rec r, TLRPC.InputReplyTo reply) {
        if (r.peer >= 0) return;
        r.reply = reply == null ? 0 : reply.reply_to_msg_id;
        r.topic = rootId(r.peer, reply);
        if (forum(-r.peer) && r.topic == 0) r.topic = 1;
        prefs().edit().putInt("sent:" + (-r.peer), now()).apply();
        if (r.topic > 0 && linked(-r.peer) != 0) {
            String key = "comments:" + r.peer + ":" + r.topic;
            world().edit().putInt(key, world().getInt(key, 0) + 1).apply();
        }
        save();
    }

    private static void decorateThread(TLRPC.Message m, Rec r) {
        if (r.peer >= 0) return;
        if (r.reply != 0 || r.topic > 1) {
            TLRPC.TL_messageReplyHeader h = new TLRPC.TL_messageReplyHeader();
            h.forum_topic = forum(-r.peer);
            h.reply_to_msg_id = r.reply != 0 ? r.reply : r.topic;
            h.flags = 16;
            if (r.topic != 0 && r.topic != h.reply_to_msg_id) {
                h.reply_to_top_id = r.topic;
                h.flags |= 2;
            }
            m.reply_to = h;
            m.flags |= 8;
        }
        long group = linked(-r.peer);
        if (m.post && group != 0) {
            TLRPC.TL_messageReplies replies = new TLRPC.TL_messageReplies();
            replies.comments = true;
            replies.flags = 1;
            replies.channel_id = group;
            replies.replies = world().getInt("comments:" + (-group) + ":" + r.id, 0);
            replies.replies_pts = 1 + replies.replies;
            m.replies = replies;
            m.flags |= 1 << 23;
        }
    }

    private static void discussionCopy(int account, Rec post, Chat channel) {
        if (!channel.broadcast || linked(channel.id) == 0) return;
        Chat group = chatById(linked(channel.id));
        if (group == null) return;
        Rec copy = new Rec();
        copy.peer = -group.id;
        copy.id = post.id;
        copy.date = post.date;
        copy.text = post.text;
        copy.mid = post.mid;
        copy.mkind = post.mkind;
        copy.mpath = post.mpath;
        copy.mx = post.mx;
        copy.mname = post.mname;
        copy.mmime = post.mmime;
        copy.mw = post.mw;
        copy.mh = post.mh;
        copy.from = selfId();
        group.pts++;
        putGlobal(group);
        if (sees(group, selfId())) {
            records.add(copy);
            save();
            deliver(account, copy, true);
        }
        crossChat(account, copy, group);
    }

    private static JSONObject topics(Chat c) {
        JSONObject all = data("topics:" + c.id);
        try {
            if (!all.has("1"))
                all.put(
                        "1",
                        new JSONObject()
                                .put("title", "Общее")
                                .put("owner", c.owner)
                                .put("date", c.date));
        } catch (Exception e) {
            throw failure("TOPIC_INVALID");
        }
        return all;
    }

    private static TLRPC.TL_messages_forumTopics listTopics(
            int account, Chat c, String search, ArrayList<Integer> ids, int offset, int limit)
            throws Exception {
        JSONObject all = topics(c);
        TLRPC.TL_messages_forumTopics result = new TLRPC.TL_messages_forumTopics();
        ArrayList<TLRPC.TL_forumTopic> rows = new ArrayList<>();
        for (java.util.Iterator<String> it = all.keys(); it.hasNext(); ) {
            String key = it.next();
            JSONObject o = all.getJSONObject(key);
            int id = Integer.parseInt(key);
            if (ids != null && !ids.contains(id)) continue;
            TLRPC.TL_forumTopic t = new TLRPC.TL_forumTopic();
            t.id = id;
            t.title = o.getString("title");
            if (search != null
                    && !t.title
                            .toLowerCase(java.util.Locale.ROOT)
                            .contains(search.toLowerCase(java.util.Locale.ROOT))) continue;
            t.peer = peerOf(-c.id);
            t.from_id = peer(o.getLong("owner"));
            t.my = o.getLong("owner") == selfId();
            t.date = o.getInt("date");
            t.closed = o.optBoolean("closed");
            t.hidden = o.optBoolean("hidden");
            t.pinned = o.optBoolean("pin");
            t.pinnedOrder = o.optInt("order");
            t.icon_color = o.optInt("color", 0x6fb9f0);
            t.icon_emoji_id = o.optLong("icon");
            if (t.icon_emoji_id != 0) t.flags |= 1;
            t.notify_settings = new TLRPC.TL_peerNotifySettings();
            t.top_message = id;
            for (Rec r : records)
                if (r.peer == -c.id && (r.topic == id || r.id == id || id == 1 && r.topic == 0))
                    t.top_message = Math.max(t.top_message, r.id);
            t.read_inbox_max_id = t.read_outbox_max_id = t.top_message;
            rows.add(t);
        }
        java.util.Collections.sort(
                rows,
                (x, y) ->
                        x.pinned != y.pinned
                                ? (x.pinned ? -1 : 1)
                                : x.pinned
                                        ? Integer.compare(x.pinnedOrder, y.pinnedOrder)
                                        : Integer.compare(y.top_message, x.top_message));
        result.count = rows.size();
        result.pts = c.pts;
        boolean skip = offset != 0;
        for (TLRPC.TL_forumTopic t : rows) {
            if (skip) {
                if (t.id == offset) skip = false;
                continue;
            }
            if (limit > 0 && result.topics.size() >= limit) break;
            result.topics.add(t);
            Rec r = localMessage(-c.id, t.top_message);
            if (r != null) result.messages.add(build(r, false));
        }
        addUsers(result.users, account);
        addChats(result.chats);
        return result;
    }

    private static TLObject communities(int account, TLObject req) throws Exception {
        Chat c;
        if (req instanceof TLRPC.TL_channels_getGroupsForDiscussion) {
            TLRPC.TL_messages_chats r = new TLRPC.TL_messages_chats();
            for (Chat g : chats)
                if (!g.broadcast && isAdmin(g, selfId()) && linked(g.id) == 0)
                    r.chats.add(channelOf(g));
            return r;
        }
        if (req instanceof TLRPC.TL_channels_setDiscussionGroup) {
            TLRPC.TL_channels_setDiscussionGroup q = (TLRPC.TL_channels_setDiscussionGroup) req;
            long a = channelIdOf(q.broadcast), b = channelIdOf(q.group);
            if (a != 0 && !memberChat(a, true).broadcast || b != 0 && memberChat(b, true).broadcast)
                throw failure("CHANNEL_INVALID");
            SharedPreferences.Editor edit = world().edit();
            for (long id : new long[] {a, b})
                if (id != 0 && linked(id) != 0) {
                    memberChat(linked(id), true);
                    edit.remove("link:" + linked(id)).remove("link:" + id);
                }
            if (a != 0 && b != 0) edit.putLong("link:" + a, b).putLong("link:" + b, a);
            edit.apply();
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TLRPC.TL_messages_getDiscussionMessage) {
            TLRPC.TL_messages_getDiscussionMessage q = (TLRPC.TL_messages_getDiscussionMessage) req;
            c = memberChat(-toId(q.peer), false);
            long group = c.broadcast ? linked(c.id) : c.id;
            memberChat(group, false);
            TLRPC.TL_messages_discussionMessage r = new TLRPC.TL_messages_discussionMessage();
            Rec copy = localMessage(-group, q.msg_id), original = localMessage(-c.id, q.msg_id);
            if (copy == null) throw failure("MSG_ID_INVALID");
            r.messages.add(build(copy, false));
            if (original != null && copy != original) r.messages.add(build(original, false));
            addUsers(r.users, account);
            addChats(r.chats);
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getReplies) {
            TLRPC.TL_messages_getReplies q = (TLRPC.TL_messages_getReplies) req;
            c = memberChat(-toId(q.peer), false);
            TLRPC.TL_messages_channelMessages r = new TLRPC.TL_messages_channelMessages();
            r.pts = c.pts;
            for (int i = records.size() - 1; i >= 0; i--) {
                Rec x = records.get(i);
                if (x.peer != -c.id
                        || x.id == q.msg_id
                        || (x.topic != q.msg_id && !(q.msg_id == 1 && x.topic == 0 && forum(c.id))))
                    continue;
                r.count++;
                if (q.offset_id != 0 && x.id >= q.offset_id
                        || q.limit > 0 && r.messages.size() >= q.limit) continue;
                r.messages.add(build(x, false));
            }
            addUsers(r.users, account);
            addChats(r.chats);
            return r;
        }
        if (req instanceof TLRPC.TL_channels_toggleJoinRequest) {
            TLRPC.TL_channels_toggleJoinRequest q = (TLRPC.TL_channels_toggleJoinRequest) req;
            c = memberChat(channelIdOf(q.channel), true);
            world().edit().putBoolean("approval:" + c.id, q.enabled).apply();
        } else if (req instanceof TLRPC.TL_channels_toggleParticipantsHidden) {
            TLRPC.TL_channels_toggleParticipantsHidden q =
                    (TLRPC.TL_channels_toggleParticipantsHidden) req;
            c = memberChat(channelIdOf(q.channel), true);
            world().edit().putBoolean("hiddenMembers:" + c.id, q.enabled).apply();
        } else if (req instanceof TLRPC.TL_messages_toggleNoForwards) {
            TLRPC.TL_messages_toggleNoForwards q = (TLRPC.TL_messages_toggleNoForwards) req;
            if (toId(q.peer) >= 0) return null;
            c = memberChat(-toId(q.peer), true);
            world().edit().putBoolean("protected:" + c.id, q.enabled).apply();
        } else if (req instanceof TLRPC.TL_channels_toggleForum) {
            TLRPC.TL_channels_toggleForum q = (TLRPC.TL_channels_toggleForum) req;
            c = memberChat(channelIdOf(q.channel), true);
            if (c.broadcast) throw failure("MEGAGROUP_REQUIRED");
            world().edit()
                    .putBoolean("forum:" + c.id, q.enabled)
                    .putBoolean("tabs:" + c.id, q.tabs)
                    .apply();
        } else if (req instanceof TLRPC.TL_channels_toggleViewForumAsMessages) {
            TLRPC.TL_channels_toggleViewForumAsMessages q =
                    (TLRPC.TL_channels_toggleViewForumAsMessages) req;
            c = memberChat(channelIdOf(q.channel_id), false);
            prefs().edit().putBoolean("flat:" + c.id, q.enabled).apply();
        } else if (req instanceof TLRPC.TL_channels_toggleSlowMode) {
            TLRPC.TL_channels_toggleSlowMode q = (TLRPC.TL_channels_toggleSlowMode) req;
            c = memberChat(channelIdOf(q.channel), true);
            world().edit().putInt("slow:" + c.id, Math.max(0, q.seconds)).apply();
        } else if (req instanceof TLRPC.TL_channels_toggleSignatures) {
            TLRPC.TL_channels_toggleSignatures q = (TLRPC.TL_channels_toggleSignatures) req;
            c = memberChat(channelIdOf(q.channel), true);
            world().edit().putBoolean("sign:" + c.id, q.signatures_enabled).apply();
        } else if (req instanceof TLRPC.TL_messages_editChatDefaultBannedRights) {
            TLRPC.TL_messages_editChatDefaultBannedRights q =
                    (TLRPC.TL_messages_editChatDefaultBannedRights) req;
            c = memberChat(-toId(q.peer), true);
            world().edit().putString("ban:" + c.id + ":0", packTL(q.banned_rights)).apply();
        } else if (req instanceof TL_forum.TL_messages_getForumTopics) {
            TL_forum.TL_messages_getForumTopics q = (TL_forum.TL_messages_getForumTopics) req;
            return listTopics(
                    account, memberChat(-toId(q.peer), false), q.q, null, q.offset_topic, q.limit);
        } else if (req instanceof TL_forum.TL_messages_getForumTopicsByID) {
            TL_forum.TL_messages_getForumTopicsByID q =
                    (TL_forum.TL_messages_getForumTopicsByID) req;
            return listTopics(account, memberChat(-toId(q.peer), false), null, q.topics, 0, 0);
        } else if (req instanceof TL_forum.TL_messages_createForumTopic) {
            TL_forum.TL_messages_createForumTopic q = (TL_forum.TL_messages_createForumTopic) req;
            c = memberChat(-toId(q.peer), false);
            if (!forum(c.id) || q.title == null || q.title.trim().isEmpty())
                throw failure("TOPIC_TITLE_INVALID");
            if (!isAdmin(c, selfId())
                    && (restrictions(c.id, 0).manage_topics
                            || restrictions(c.id, selfId()).manage_topics))
                throw failure("CHAT_ADMIN_REQUIRED");
            Rec r = add(-c.id, true, q.title);
            r.topic = r.id;
            r.mkind = "topic";
            r.mw = q.icon_color;
            r.mid = q.icon_emoji_id;
            storeData(
                    "topics:" + c.id,
                    topics(c)
                            .put(
                                    "" + r.id,
                                    new JSONObject()
                                            .put("title", r.text)
                                            .put("owner", selfId())
                                            .put("date", r.date)
                                            .put("color", r.mw)
                                            .put("icon", r.mid)));
            save();
            return chanSent(account, r, q.random_id);
        } else if (req instanceof TL_forum.TL_messages_editForumTopic) {
            TL_forum.TL_messages_editForumTopic q = (TL_forum.TL_messages_editForumTopic) req;
            c = memberChat(-toId(q.peer), false);
            JSONObject all = topics(c), t = all.getJSONObject("" + q.topic_id);
            if (!isAdmin(c, selfId()) && t.optLong("owner") != selfId())
                throw failure("CHAT_ADMIN_REQUIRED");
            if (q.title != null && !q.title.trim().isEmpty()) t.put("title", q.title);
            if ((q.flags & 2) != 0) t.put("icon", q.icon_emoji_id);
            if ((q.flags & 4) != 0) t.put("closed", q.closed);
            if ((q.flags & 8) != 0) t.put("hidden", q.hidden);
            storeData("topics:" + c.id, all);
        } else if (req instanceof TL_forum.TL_messages_updatePinnedForumTopic) {
            TL_forum.TL_messages_updatePinnedForumTopic q =
                    (TL_forum.TL_messages_updatePinnedForumTopic) req;
            c = memberChat(-toId(q.peer), true);
            JSONObject all = topics(c);
            all.getJSONObject("" + q.topic_id).put("pin", q.pinned);
            storeData("topics:" + c.id, all);
        } else if (req instanceof TL_forum.TL_messages_reorderPinnedForumTopics) {
            TL_forum.TL_messages_reorderPinnedForumTopics q =
                    (TL_forum.TL_messages_reorderPinnedForumTopics) req;
            c = memberChat(-toId(q.peer), true);
            JSONObject all = topics(c);
            for (int i = 0; i < q.order.size(); i++)
                all.getJSONObject("" + q.order.get(i)).put("order", i).put("pin", true);
            storeData("topics:" + c.id, all);
        } else if (req instanceof TL_forum.TL_messages_deleteTopicHistory) {
            TL_forum.TL_messages_deleteTopicHistory q =
                    (TL_forum.TL_messages_deleteTopicHistory) req;
            c = memberChat(-toId(q.peer), true);
            if (q.top_msg_id <= 1) throw failure("TOPIC_ID_INVALID");
            JSONObject all = topics(c);
            if (all.remove("" + q.top_msg_id) == null) throw failure("TOPIC_ID_INVALID");
            storeData("topics:" + c.id, all);
            final long dialog = -c.id;
            for (long pid : allProfiles())
                asProfile(
                        pid,
                        () -> {
                            records.removeIf(x -> x.peer == dialog && x.topic == q.top_msg_id);
                            save();
                            return true;
                        });
            TLRPC.TL_messages_affectedHistory r = new TLRPC.TL_messages_affectedHistory();
            r.pts = c.pts;
            return r;
        } else return null;
        for (long pid : c.members) pushTo(account, c, pid);
        pushTo(account, c, c.owner);
        return chatUpdates(c, null, account);
    }

    // Keep channel archives separate without switching the account that uploaded the file.
    private static long storyScope;

    private static long storyOwner() {
        return storyScope == 0 ? selfId() : storyScope;
    }

    private static SharedPreferences storyPrefs() {
        return prefsOf(storyOwner());
    }

    private static <T> T inStories(long owner, java.util.function.Supplier<T> action) {
        if (owner == storyOwner()) return action.get();
        long previous = storyScope;
        ArrayList<Story> snapshot = new ArrayList<>(stories);
        try {
            storyScope = owner;
            loadStories();
            return action.get();
        } finally {
            stories.clear();
            stories.addAll(snapshot);
            storyScope = previous;
        }
    }

    private static boolean managesStories(long pid) {
        if (pid > 0) return pid == selfId();
        Chat c = chatById(-pid);
        return c != null && isAdmin(c, selfId());
    }

    private static TLObject scopedStoryAction(int account, TLObject req) throws Exception {
        TLRPC.InputPeer peer;
        if (req instanceof TL_stories.TL_stories_sendStory)
            peer = ((TL_stories.TL_stories_sendStory) req).peer;
        else if (req instanceof TL_stories.TL_stories_editStory)
            peer = ((TL_stories.TL_stories_editStory) req).peer;
        else if (req instanceof TL_stories.togglePinned)
            peer = ((TL_stories.togglePinned) req).peer;
        else if (req instanceof TL_stories.TL_stories_deleteStories)
            peer = ((TL_stories.TL_stories_deleteStories) req).peer;
        else if (req instanceof TL_stories.TL_stories_getStoryViewsList)
            peer = ((TL_stories.TL_stories_getStoryViewsList) req).peer;
        else return storyActions(account, req);
        long owner = toId(peer);
        if (!managesStories(owner)) throw failure("CHAT_ADMIN_REQUIRED");
        return inStories(
                owner,
                () -> {
                    try {
                        if (req instanceof TL_stories.TL_stories_sendStory)
                            return answerStory(account, req);
                        return storyActions(account, req);
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw failure("STORY_INVALID");
                    }
                });
    }

    private static TL_account.TL_businessChatLink readLink(String encoded) {
        SerializedData in = unpack(encoded);
        return TL_account.TL_businessChatLink.TLdeserialize(in, in.readInt32(true), true);
    }

    private static TLObject businessLinks(int account, TLObject req) throws Exception {
        String key = "businessLinks:" + selfId();
        JSONObject links = data(key);
        if (req instanceof TL_account.getBusinessChatLinks) {
            TL_account.businessChatLinks out = new TL_account.businessChatLinks();
            for (java.util.Iterator<String> it = links.keys(); it.hasNext(); )
                out.links.add(readLink(links.getString(it.next())));
            return out;
        }
        if (req instanceof TL_account.resolveBusinessChatLink) {
            String slug = ((TL_account.resolveBusinessChatLink) req).slug;
            for (long pid : allProfiles()) {
                String storage = "businessLinks:" + pid;
                JSONObject source = data(storage);
                if (!source.has(slug)) continue;
                TL_account.TL_businessChatLink link = readLink(source.getString(slug));
                TL_account.resolvedBusinessChatLinks out =
                        new TL_account.resolvedBusinessChatLinks();
                out.peer = peer(pid);
                out.message = link.message;
                out.entities = link.entities;
                out.flags = link.flags & 1;
                addUsers(out.users, account);
                link.views++;
                storeData(storage, source.put(slug, packTL(link)));
                return out;
            }
            throw failure("BUSINESS_CHAT_LINK_NOT_FOUND");
        }
        if (req instanceof TL_account.deleteBusinessChatLink) {
            links.remove(((TL_account.deleteBusinessChatLink) req).slug);
            storeData(key, links);
            return new TLRPC.TL_boolTrue();
        }
        TL_account.TL_inputBusinessChatLink input;
        TL_account.TL_businessChatLink link;
        String slug;
        if (req instanceof TL_account.createBusinessChatLink) {
            input = ((TL_account.createBusinessChatLink) req).link;
            slug = java.util.UUID.randomUUID().toString().replace("-", "");
            link = new TL_account.TL_businessChatLink();
            link.link = "https://t.me/m/" + slug;
        } else if (req instanceof TL_account.editBusinessChatLink) {
            TL_account.editBusinessChatLink q = (TL_account.editBusinessChatLink) req;
            input = q.link;
            slug = q.slug;
            if (!links.has(slug)) throw failure("BUSINESS_CHAT_LINK_NOT_FOUND");
            link = readLink(links.getString(slug));
        } else return null;
        link.message = input.message == null ? "" : input.message;
        link.title = input.title;
        link.entities = input.entities;
        link.flags =
                (link.title == null ? 0 : 2)
                        | (link.entities == null || link.entities.isEmpty() ? 0 : 1);
        storeData(key, links.put(slug, packTL(link)));
        return link;
    }

    private static String assetKey(String name) {
        return name.startsWith("+")
                ? "p:" + name.substring(1)
                : "u:" + name.toLowerCase(java.util.Locale.ROOT);
    }

    private static java.util.Set<String> numbers(long pid) {
        SharedPreferences sp = prefsOf(pid);
        java.util.Set<String> result =
                new java.util.TreeSet<>(
                        sp.getStringSet("numbers", java.util.Collections.emptySet()));
        String current = sp.getString("coll_phone", "");
        if (!current.isEmpty()) result.add(current);
        return result;
    }

    private static long gramAmount(String value) {
        java.math.BigDecimal amount = new java.math.BigDecimal(value.trim().replace(',', '.'));
        if (amount.signum() <= 0
                || amount.compareTo(java.math.BigDecimal.valueOf(90000000)) > 0
                || amount.scale() > 9) throw new NumberFormatException("PRICE_INVALID");
        return amount.movePointRight(9).longValueExact();
    }

    private static void closeOffers(String name) throws Exception {
        JSONArray all = uoffers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i);
            if ("open".equals(o.optString("state")) && name.equalsIgnoreCase(o.optString("name"))) {
                o.put("state", "cancelled");
                wbalAdd(o.getLong("from"), o.getLong("nano"), "Возврат предложения • " + name);
            }
        }
        uoffersSave(all);
    }

    private static JSONObject auctionFor(String name) {
        return data("fragmentBids").optJSONObject(assetKey(name));
    }

    private static int nextSettlement;

    private static void settleAuctions() {
        if (now() < nextSettlement) return;
        nextSettlement = now() + 5;
        try {
            JSONObject bids = data("fragmentBids");
            JSONArray names = bids.names();
            if (names == null) return;
            for (int i = 0; i < names.length(); i++) {
                String key = names.getString(i);
                JSONObject a = bids.getJSONObject(key);
                int ends = a.getInt("ends");
                if (ends > now()) {
                    nextSettlement = Math.min(nextSettlement, ends);
                    continue;
                }
                String name = a.getString("name");
                long bidder = a.optLong("bidder"),
                        owner = a.getLong("owner"),
                        amount = a.optLong("amount");
                bids.remove(key);
                storeData("fragmentBids", bids);
                if (bidder == 0) continue;
                if (unameOwner(name) != owner) wbalAdd(bidder, amount, "Возврат ставки • " + name);
                else {
                    wbalAdd(owner, amount * 98 / 100, "Аукцион • " + name);
                    unameMove(name, owner, bidder, amount / (double) NANO);
                    fragSay(bidder, "Вы выиграли аукцион • " + name, null);
                    fragSay(owner, "Лот продан • " + name, null);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static JSONObject fragmentApi(JSONObject in) throws Exception {
        long me = selfId();
        String op = in.optString("op", "state"), name = in.optString("name", "").trim();
        String arg = in.optString("arg", "");
        String key = assetKey(name);
        settleAuctions();
        unameSweep();
        long owner = unameOwner(name);
        if ("auction".equals(op) || "bid".equals(op) || "stop".equals(op)) {
            JSONObject bids = data("fragmentBids"), a = bids.optJSONObject(key);
            if ("auction".equals(op)) {
                if (owner != me || a != null) throw failure("OWNER_INVALID");
                long start = gramAmount(arg);
                int hours = Math.max(1, Math.min(168, in.optInt("hours", 24)));
                closeOffers(name);
                JSONObject vals = unameVals(name);
                vals.remove("sale");
                unameSaveVals(name, vals);
                bids.put(
                        key,
                        new JSONObject()
                                .put("name", name)
                                .put("owner", me)
                                .put("start", start)
                                .put("ends", now() + hours * 3600)
                                .put("bids", new JSONArray()));
            } else if ("stop".equals(op)) {
                if (a == null || owner != me || a.optLong("bidder") != 0)
                    throw failure("AUCTION_LOCKED");
                bids.remove(key);
            } else {
                if (a == null
                        || owner == me
                        || a.getLong("owner") != owner
                        || a.getInt("ends") <= now()) throw failure("AUCTION_INVALID");
                long amount = gramAmount(arg),
                        prev = a.optLong("bidder"),
                        price = a.optLong("amount");
                if (amount < a.getLong("start") || amount <= price) throw failure("BID_TOO_LOW");
                long needed = prev == me ? amount - price : amount;
                if (needed > wbalOf(me)) throw failure("BALANCE_TOO_LOW");
                wbalAdd(me, -needed, "Ставка • " + name);
                if (prev != 0 && prev != me) wbalAdd(prev, price, "Ставка перебита • " + name);
                a.put("amount", amount).put("bidder", me);
                a.getJSONArray("bids")
                        .put(
                                new JSONObject()
                                        .put("who", plabel(me))
                                        .put("price", amount / (double) NANO)
                                        .put("date", now()));
            }
            storeData("fragmentBids", bids);
            nextSettlement = 0;
        } else if ("favorite".equals(op)) {
            java.util.Set<String> fav =
                    new java.util.HashSet<>(
                            prefs().getStringSet("favorites", java.util.Collections.emptySet()));
            if (!fav.add(key)) fav.remove(key);
            prefs().edit().putStringSet("favorites", fav).apply();
        } else if (!"state".equals(op)) {
            if ("buy".equals(op)
                    && (owner != in.optLong("owner")
                            || Double.compare(unameSale(name), in.optDouble("price", -1)) != 0))
                throw failure("PRICE_CHANGED");
            String error = unameDo(me, op, name, arg, in.optString("hours", "48"));
            if (error != null) return new JSONObject().put("ok", false).put("error", error);
        }
        JSONArray assets = new JSONArray(), profiles = new JSONArray(), offers = new JSONArray();
        for (long pid : allProfiles()) {
            String title = plabel(pid);
            if (pid != me) profiles.put(new JSONObject().put("id", "" + pid).put("title", title));
            SharedPreferences sp = prefsOf(pid);
            JSONArray names = new JSONArray(sp.getString("coll_users", "[]"));
            for (String number : numbers(pid)) names.put("+" + number);
            for (int i = 0; i < names.length(); i++) {
                String n = names.getString(i);
                JSONObject v = unameVals(n), bid = auctionFor(n);
                JSONObject row =
                        new JSONObject()
                                .put("name", n)
                                .put("owner", "" + pid)
                                .put("label", title)
                                .put("mine", pid == me)
                                .put("price", v.optDouble("sale", 0))
                                .put("value", v.optDouble("ton", 0))
                                .put("history", v.optJSONArray("history"))
                                .put(
                                        "favorite",
                                        prefs().getStringSet(
                                                        "favorites",
                                                        java.util.Collections.emptySet())
                                                .contains(assetKey(n)))
                                .put(
                                        "active",
                                        n.startsWith("+")
                                                ? n.substring(1)
                                                        .equals(sp.getString("coll_phone", ""))
                                                : n.equalsIgnoreCase(sp.getString("username", "")));
                if (bid != null)
                    row.put(
                            "auction",
                            new JSONObject()
                                    .put(
                                            "price",
                                            bid.optLong("amount", bid.getLong("start"))
                                                    / (double) NANO)
                                    .put("ends", bid.getInt("ends"))
                                    .put("bids", bid.getJSONArray("bids"))
                                    .put("leading", bid.optLong("bidder") == me));
                assets.put(row);
            }
        }
        JSONArray all = uoffers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i);
            boolean incoming = o.getLong("to") == me;
            if ("open".equals(o.optString("state")) && (incoming || o.getLong("from") == me))
                offers.put(
                        new JSONObject()
                                .put("id", o.getInt("id"))
                                .put("name", o.getString("name"))
                                .put("incoming", incoming)
                                .put("price", o.getLong("nano") / (double) NANO)
                                .put("ends", o.getInt("exp"))
                                .put("who", plabel(o.getLong(incoming ? "from" : "to"))));
        }
        return new JSONObject()
                .put("ok", true)
                .put("assets", assets)
                .put("profiles", profiles)
                .put("offers", offers)
                .put("balance", wbalOf(me) / (double) NANO)
                .put("user", plabel(me));
    }

    private static JSONObject stickersApi(int account, JSONObject in) throws Exception {
        loadPacks();
        String op = in.optString("op", "state");
        Pack p = packById(in.optLong("id"));
        ArrayList<Long> installed = instPacks();
        if ("new".equals(op) || "add".equals(op)) {
            boolean create = "new".equals(op);
            if (create) {
                p = new Pack();
                p.id = 9200000000000L + nextStickerId();
                p.owner = selfId();
                p.title = in.getString("title").trim();
                p.shortName = in.getString("short").trim();
                p.emoji = in.optBoolean("emoji");
                if (p.title.isEmpty()
                        || !p.shortName.matches("[a-zA-Z][a-zA-Z0-9_]{2,63}")
                        || packByShort(p.shortName) != null) throw failure("SHORT_NAME_INVALID");
            }
            if (p == null || p.owner != selfId()) throw failure("OWNER_INVALID");
            String ext = in.getString("ext").toLowerCase(java.util.Locale.ROOT);
            if (!ext.matches("png|webp|tgs")) throw failure("STICKER_FORMAT_INVALID");
            byte[] bytes =
                    android.util.Base64.decode(in.getString("file"), android.util.Base64.DEFAULT);
            if (bytes.length < 12 || bytes.length > 2097152) throw failure("STICKER_FILE_INVALID");
            if ("tgs".equals(ext)) {
                if (bytes[0] != 31 || bytes[1] != (byte) 139)
                    throw failure("STICKER_FORMAT_INVALID");
            } else {
                android.graphics.BitmapFactory.Options bounds =
                        new android.graphics.BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                if (bounds.outWidth < 1
                        || bounds.outHeight < 1
                        || bounds.outWidth > 2048
                        || bounds.outHeight > 2048
                        || !("image/" + ext).equals(bounds.outMimeType))
                    throw failure("STICKER_FORMAT_INVALID");
            }
            PackItem it = new PackItem();
            it.id = 9100000000000L + nextStickerId();
            it.alt = in.optString("alt", "😀");
            File out = new File(dir(), "stk_" + it.id + "." + ext);
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(bytes);
            }
            it.file = out.getAbsolutePath();
            p.items.add(it);
            p.ver++;
            if (create) {
                packs.add(p);
                installed.add(0, p.id);
                setInstPacks(installed);
            }
            savePacks();
        } else if ("thumb".equals(op)) {
            PackItem item = p == null ? null : itemOf(p, in.optLong("item"));
            return new JSONObject()
                    .put("ok", true)
                    .put("png", item == null ? "" : thumbOf(item.file));
        } else if ("install".equals(op) && p != null) {
            if (!installed.remove(Long.valueOf(p.id))) installed.add(0, p.id);
            setInstPacks(installed);
        } else if (!"state".equals(op)) {
            if (p == null || p.owner != selfId()) throw failure("OWNER_INVALID");
            if ("delete".equals(op)) {
                packs.remove(p);
                for (long id : allProfiles()) {
                    final long packId = p.id;
                    asProfile(
                            id,
                            () -> {
                                ArrayList<Long> ids = instPacks();
                                ids.remove(Long.valueOf(packId));
                                setInstPacks(ids);
                                return true;
                            });
                }
                installed = instPacks();
            } else if ("rename".equals(op) && !in.optString("title").trim().isEmpty())
                p.title = in.getString("title").trim();
            else {
                PackItem it = itemOf(p, in.getLong("item"));
                if (it == null) throw failure("STICKER_INVALID");
                if ("remove".equals(op) && p.items.size() > 1) p.items.remove(it);
                else if ("first".equals(op)) {
                    p.items.remove(it);
                    p.items.add(0, it);
                } else throw failure("STICKER_INVALID");
            }
            p.ver++;
            savePacks();
        }
        JSONArray sets = new JSONArray();
        for (Pack set : packs) {
            JSONArray items = new JSONArray();
            for (PackItem it : set.items)
                items.put(new JSONObject().put("id", "" + it.id).put("alt", it.alt));
            sets.put(
                    new JSONObject()
                            .put("id", "" + set.id)
                            .put("title", set.title)
                            .put("short", set.shortName)
                            .put("emoji", set.emoji)
                            .put("mine", set.owner == selfId())
                            .put("items", items)
                            .put("installed", installed.contains(set.id)));
        }
        return new JSONObject()
                .put("ok", true)
                .put("packs", sets)
                .put("selected", p == null ? "" : "" + p.id);
    }

    private static void requestEntry(Chat c) {
        if (restrictions(c.id, selfId()).view_messages) throw failure("USER_BANNED_IN_CHANNEL");
        if (!world().getBoolean("approval:" + c.id, false)) return;
        JSONObject requests = data("requests:" + c.id);
        try {
            requests.put("" + selfId(), now());
        } catch (Exception e) {
            throw failure("USER_ID_INVALID");
        }
        storeData("requests:" + c.id, requests);
        throw failure("INVITE_REQUEST_SENT");
    }

    private static TLObject joinRequests(int account, TLObject req) throws Exception {
        if (req instanceof TLRPC.TL_messages_getChatInviteImporters) {
            TLRPC.TL_messages_getChatInviteImporters q =
                    (TLRPC.TL_messages_getChatInviteImporters) req;
            Chat c = memberChat(-toId(q.peer), true);
            TLRPC.TL_messages_chatInviteImporters out = new TLRPC.TL_messages_chatInviteImporters();
            JSONObject pending = data("requests:" + c.id);
            ArrayList<Long> users = new ArrayList<>(c.members);
            if (q.requested) {
                users.clear();
                for (java.util.Iterator<String> it = pending.keys(); it.hasNext(); )
                    users.add(Long.parseLong(it.next()));
            }
            for (long uid : users) {
                if (q.q != null && !plabel(uid).toLowerCase().contains(q.q.toLowerCase())) continue;
                TLRPC.TL_chatInviteImporter row = new TLRPC.TL_chatInviteImporter();
                row.user_id = uid;
                row.requested = q.requested;
                row.date = pending.optInt("" + uid, c.date);
                out.importers.add(row);
            }
            out.count = out.importers.size();
            addUsers(out.users, account);
            return out;
        }
        long target = 0;
        boolean approve;
        Chat c;
        if (req instanceof TLRPC.TL_messages_hideChatJoinRequest) {
            TLRPC.TL_messages_hideChatJoinRequest q = (TLRPC.TL_messages_hideChatJoinRequest) req;
            c = memberChat(-toId(q.peer), true);
            target = q.user_id.user_id;
            approve = q.approved;
            if (target == 0) throw failure("USER_ID_INVALID");
        } else if (req instanceof TLRPC.TL_messages_hideAllChatJoinRequests) {
            TLRPC.TL_messages_hideAllChatJoinRequests q =
                    (TLRPC.TL_messages_hideAllChatJoinRequests) req;
            c = memberChat(-toId(q.peer), true);
            approve = q.approved;
        } else return null;
        JSONObject pending = data("requests:" + c.id);
        JSONArray names = pending.names();
        if (names != null)
            for (int i = 0; i < names.length(); i++) {
                long uid = names.getLong(i);
                if (target != 0 && uid != target) continue;
                pending.remove("" + uid);
                if (approve && !sees(c, uid) && !restrictions(c.id, uid).view_messages) {
                    c.members.add(uid);
                    notifyMember(account, c, uid);
                }
            }
        storeData("requests:" + c.id, pending);
        putGlobal(c);
        return chatUpdates(c, null, account);
    }

    private static java.util.Set<String> pins(long cid) {
        return new java.util.HashSet<>(
                world().getStringSet("pins:" + cid, java.util.Collections.emptySet()));
    }

    private static boolean mediaMatches(Rec r, TLRPC.MessagesFilter f) {
        if (f instanceof TLRPC.TL_inputMessagesFilterPinned)
            return pins(-r.peer).contains("" + r.id);
        if (f instanceof TLRPC.TL_inputMessagesFilterPoll) return "poll".equals(r.mkind);
        if (f instanceof TLRPC.TL_inputMessagesFilterPhotos) return "photo".equals(r.mkind);
        if (f instanceof TLRPC.TL_inputMessagesFilterDocument)
            return "doc".equals(r.mkind) && r.mx.isEmpty();
        if (f instanceof TLRPC.TL_inputMessagesFilterMusic) return r.mx.startsWith("A\t");
        if (f instanceof TLRPC.TL_inputMessagesFilterUrl) return LINK_RE.matcher(r.text).find();
        boolean video = r.mx.startsWith("video:"), round = false, voice = r.mx.startsWith("V\t");
        if (video) {
            SerializedData in = unpack(r.mx.substring(6));
            round =
                    TLRPC.DocumentAttribute.TLdeserialize(in, in.readInt32(true), true)
                            .round_message;
        }
        if (f instanceof TLRPC.TL_inputMessagesFilterRoundVideo) return round;
        if (f instanceof TLRPC.TL_inputMessagesFilterRoundVoice) return round || voice;
        if (f instanceof TLRPC.TL_inputMessagesFilterVoice) return voice;
        if (f instanceof TLRPC.TL_inputMessagesFilterVideo) return video && !round;
        if (f instanceof TLRPC.TL_inputMessagesFilterPhotoVideo)
            return video && !round || "photo".equals(r.mkind);
        return true;
    }

    private static TLObject channelHistory(int account, TLObject req) {
        if (req instanceof TLRPC.TL_messages_search) {
            TLRPC.TL_messages_search q = (TLRPC.TL_messages_search) req;
            long dialog = toId(q.peer);
            if (dialog >= 0) return null;
            Chat c = memberChat(-dialog, false);
            TLRPC.TL_messages_channelMessages result = new TLRPC.TL_messages_channelMessages();
            result.pts = c.pts;
            for (int i = records.size() - 1; i >= 0; i--) {
                Rec r = records.get(i);
                if (r.peer != dialog
                        || q.top_msg_id != 0 && q.top_msg_id != r.topic
                        || q.min_date > r.date
                        || q.max_date > 0 && q.max_date < r.date) continue;
                if (q.from_id != null && toId(q.from_id) != (r.out ? selfId() : r.from)) continue;
                if (q.q != null
                                && !(r.text + " " + r.mname)
                                        .toLowerCase()
                                        .contains(q.q.toLowerCase())
                        || !mediaMatches(r, q.filter)) continue;
                result.count++;
                if (q.offset_id != 0 && r.id >= q.offset_id
                        || q.limit > 0 && result.messages.size() >= q.limit) continue;
                result.messages.add(build(r, false));
            }
            addUsers(result.users, account);
            addChats(result.chats);
            return result;
        }
        if (req instanceof TLRPC.TL_messages_updatePinnedMessage) {
            TLRPC.TL_messages_updatePinnedMessage q = (TLRPC.TL_messages_updatePinnedMessage) req;
            if (toId(q.peer) >= 0) return null;
            Chat c = memberChat(-toId(q.peer), false);
            if (!isAdmin(c, selfId())
                    && (c.broadcast
                            || restrictions(c.id, 0).pin_messages
                            || restrictions(c.id, selfId()).pin_messages))
                throw failure("CHAT_ADMIN_REQUIRED");
            if (localMessage(-c.id, q.id) == null) throw failure("MESSAGE_ID_INVALID");
            java.util.Set<String> ids = pins(c.id);
            if (q.unpin) ids.remove("" + q.id);
            else ids.add("" + q.id);
            world().edit().putStringSet("pins:" + c.id, ids).apply();
            TL_update.TL_updatePinnedChannelMessages u =
                    new TL_update.TL_updatePinnedChannelMessages();
            u.channel_id = c.id;
            u.pinned = !q.unpin;
            u.messages.add(q.id);
            u.pts = ++c.pts;
            u.pts_count = 1;
            putGlobal(c);
            TLRPC.TL_updates updates = chatUpdates(c, null, account);
            updates.updates.add(u);
            return updates;
        }
        if (req instanceof TLRPC.TL_messages_unpinAllMessages) {
            TLRPC.TL_messages_unpinAllMessages q = (TLRPC.TL_messages_unpinAllMessages) req;
            if (toId(q.peer) >= 0) return null;
            Chat c = memberChat(-toId(q.peer), true);
            java.util.Set<String> ids = pins(c.id);
            if (q.top_msg_id == 0) ids.clear();
            else
                for (Rec r : records)
                    if (r.peer == -c.id && r.topic == q.top_msg_id) ids.remove("" + r.id);
            world().edit().putStringSet("pins:" + c.id, ids).apply();
            TLRPC.TL_messages_affectedHistory r = new TLRPC.TL_messages_affectedHistory();
            r.pts = c.pts;
            return r;
        }
        if (req instanceof TLRPC.TL_messages_editMessage
                || req instanceof TLRPC.TL_channels_deleteMessages) {
            TLRPC.TL_messages_editMessage edit =
                    req instanceof TLRPC.TL_messages_editMessage
                            ? (TLRPC.TL_messages_editMessage) req
                            : null;
            TLRPC.TL_channels_deleteMessages del =
                    edit == null ? (TLRPC.TL_channels_deleteMessages) req : null;
            if (edit != null
                    && (toId(edit.peer) >= 0 || edit.media != null || edit.message == null))
                return null;
            long cid = edit != null ? -toId(edit.peer) : channelIdOf(del.channel);
            Chat c = memberChat(cid, false);
            ArrayList<Integer> ids = new ArrayList<>();
            if (edit != null) ids.add(edit.id);
            else ids.addAll(del.id);
            for (int id : ids) {
                Rec r = localMessage(-cid, id);
                if (r == null || "topic".equals(r.mkind) || "chcreate".equals(r.mkind))
                    throw failure("MESSAGE_ID_INVALID");
                if (!r.out && !isAdmin(c, selfId())) throw failure("CHAT_ADMIN_REQUIRED");
            }
            int pts = ++c.pts;
            putGlobal(c);
            if (del != null) {
                java.util.Set<String> pinned = pins(cid);
                for (int id : ids) pinned.remove("" + id);
                world().edit().putStringSet("pins:" + cid, pinned).apply();
            }
            TLRPC.TL_updates own = null;
            for (long pid : allProfiles())
                if (sees(c, pid)) {
                    TLRPC.TL_updates changes =
                            asProfile(
                                    pid,
                                    () -> {
                                        TLRPC.TL_updates result = new TLRPC.TL_updates();
                                        result.date = now();
                                        if (del != null) {
                                            records.removeIf(
                                                    x -> x.peer == -cid && ids.contains(x.id));
                                            TL_update.TL_updateDeleteChannelMessages u =
                                                    new TL_update.TL_updateDeleteChannelMessages();
                                            u.channel_id = cid;
                                            u.messages.addAll(ids);
                                            u.pts = pts;
                                            u.pts_count = 1;
                                            result.updates.add(u);
                                        } else {
                                            Rec x = localMessage(-cid, edit.id);
                                            if (x == null) return result;
                                            x.text = edit.message;
                                            TL_update.TL_updateEditChannelMessage u =
                                                    new TL_update.TL_updateEditChannelMessage();
                                            u.message = build(x, false);
                                            u.pts = pts;
                                            u.pts_count = 1;
                                            result.updates.add(u);
                                        }
                                        save();
                                        return result;
                                    });
                    int slot = slotOf(pid);
                    if (pid == selfId()) own = changes;
                    else if (slot >= 0)
                        Utilities.stageQueue.postRunnable(
                                () ->
                                        MessagesController.getInstance(slot)
                                                .processUpdates(changes, false));
                }
            if (edit != null) return own;
            TLRPC.TL_messages_affectedMessages out = new TLRPC.TL_messages_affectedMessages();
            out.pts = pts;
            out.pts_count = 1;
            return out;
        }
        return null;
    }

    // Persistent TL values keep formatted questions, captions and video attributes intact.
    private static String packTL(TLObject value) {
        if (value == null) return "";
        SerializedData out = new SerializedData();
        value.serializeToStream(out);
        return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);
    }

    private static SerializedData unpack(String data) {
        return new SerializedData(android.util.Base64.decode(data, android.util.Base64.DEFAULT));
    }

    private static IllegalStateException failure(String code) {
        return new IllegalStateException("ERR:" + code);
    }

    private static JSONObject data(String key) {
        try {
            return new JSONObject(world().getString(key, "{}"));
        } catch (Exception e) {
            throw failure("LOCAL_DATA_INVALID");
        }
    }

    private static void storeData(String key, JSONObject value) {
        world().edit().putString(key, value.toString()).apply();
    }

    private static Rec newPoll(long to, TLRPC.TL_inputMediaPoll input) {
        try {
            TLRPC.Poll poll = input.poll;
            if (poll == null || poll.answers.size() < 2 || poll.answers.size() > 100)
                throw failure("POLL_ANSWERS_INVALID");
            poll.id = (random.nextLong() & Long.MAX_VALUE) | 1L;
            for (int i = 0; i < poll.answers.size(); i++) {
                TLRPC.TL_pollAnswer a = new TLRPC.TL_pollAnswer();
                a.text = poll.answers.get(i).text;
                a.option = new byte[] {(byte) i};
                poll.answers.set(i, a);
            }
            if (poll.close_period > 0 && poll.close_date == 0) {
                poll.close_date = now() + poll.close_period;
                poll.flags |= 32;
            }
            JSONObject state =
                    new JSONObject()
                            .put("poll", packTL(poll))
                            .put("author", selfId())
                            .put(
                                    "correct",
                                    input.correct_answers == null
                                            ? new JSONArray()
                                            : new JSONArray(input.correct_answers))
                            .put("solution", input.solution)
                            .put("votes", new JSONObject())
                            .put("dates", new JSONObject());
            storeData("poll:" + poll.id, state);
            Rec r = add(to, true, "");
            r.mkind = "poll";
            r.mid = poll.id;
            save();
            return r;
        } catch (Exception e) {
            throw failure("POLL_INVALID");
        }
    }

    private static boolean containsInt(JSONArray a, int n) {
        if (a != null) for (int i = 0; i < a.length(); i++) if (a.optInt(i, -1) == n) return true;
        return false;
    }

    private static TLRPC.TL_messageMediaPoll pollMedia(long id) throws Exception {
        JSONObject state = data("poll:" + id);
        SerializedData in = unpack(state.getString("poll"));
        TLRPC.Poll p = TLRPC.Poll.TLdeserialize(in, true);
        p.creator = state.getLong("author") == selfId();
        p.closed |= state.optBoolean("closed") || p.close_date > 0 && p.close_date <= now();
        JSONObject votes = state.getJSONObject("votes");
        JSONArray mine = votes.optJSONArray("" + selfId());
        TLRPC.TL_pollResults res = new TLRPC.TL_pollResults();
        boolean visible = p.closed || !p.hide_results_until_close;
        res.flags = 6;
        res.total_voters = votes.length();
        for (int i = 0; i < p.answers.size(); i++) {
            TLRPC.TL_pollAnswerVoters count = new TLRPC.TL_pollAnswerVoters();
            if (visible) {
                count.flags = 4;
                count.recent_voters = new ArrayList<>();
            }
            count.option = p.answers.get(i).option;
            count.chosen = containsInt(mine, i);
            count.correct =
                    (p.closed || mine != null) && containsInt(state.optJSONArray("correct"), i);
            if (visible)
                for (java.util.Iterator<String> it = votes.keys(); it.hasNext(); )
                    if (containsInt(votes.optJSONArray(it.next()), i)) count.voters++;
            res.results.add(count);
        }
        if ((mine != null || p.closed) && !state.optString("solution").isEmpty()) {
            res.flags |= 16;
            res.solution = state.getString("solution");
        }
        TLRPC.TL_messageMediaPoll media = new TLRPC.TL_messageMediaPoll();
        media.poll = p;
        media.results = res;
        return media;
    }

    private static Rec localMessage(long dialog, int id) {
        for (Rec r : records) if (r.id == id && r.peer == dialog) return r;
        return null;
    }

    private static TLObject ballots(int account, TLObject req) throws Exception {
        long dialog;
        int id;
        if (req instanceof TLRPC.TL_messages_sendVote) {
            TLRPC.TL_messages_sendVote q = (TLRPC.TL_messages_sendVote) req;
            dialog = toId(q.peer);
            id = q.msg_id;
        } else if (req instanceof TLRPC.TL_messages_getPollResults) {
            TLRPC.TL_messages_getPollResults q = (TLRPC.TL_messages_getPollResults) req;
            dialog = toId(q.peer);
            id = q.msg_id;
        } else if (req instanceof TLRPC.TL_messages_getPollVotes) {
            TLRPC.TL_messages_getPollVotes q = (TLRPC.TL_messages_getPollVotes) req;
            dialog = toId(q.peer);
            id = q.id;
        } else if (req instanceof TLRPC.TL_messages_editMessage
                && ((TLRPC.TL_messages_editMessage) req).media instanceof TLRPC.TL_inputMediaPoll) {
            TLRPC.TL_messages_editMessage q = (TLRPC.TL_messages_editMessage) req;
            dialog = toId(q.peer);
            id = q.id;
        } else return null;
        Rec r = localMessage(dialog, id);
        if (r == null || !"poll".equals(r.mkind)) throw failure("POLL_INVALID");
        String key = "poll:" + r.mid, me = "" + selfId();
        JSONObject state = data(key), votes = state.getJSONObject("votes");
        TLRPC.Poll p = pollMedia(r.mid).poll;
        if (req instanceof TLRPC.TL_messages_getPollVotes) {
            if (!p.public_voters || (!p.closed && p.hide_results_until_close))
                throw failure("POLL_VOTE_REQUIRED");
            TLRPC.TL_messages_getPollVotes q = (TLRPC.TL_messages_getPollVotes) req;
            TLRPC.TL_messages_votesList list = new TLRPC.TL_messages_votesList();
            for (java.util.Iterator<String> it = votes.keys(); it.hasNext(); ) {
                String who = it.next();
                JSONArray marked = votes.getJSONArray(who);
                if (q.option != null && q.option.length > 0 && !containsInt(marked, q.option[0]))
                    continue;
                TLRPC.TL_messagePeerVoteMultiple v = new TLRPC.TL_messagePeerVoteMultiple();
                v.peer = peer(Long.parseLong(who));
                v.date = state.getJSONObject("dates").optInt(who);
                for (int i = 0; i < marked.length(); i++)
                    v.options.add(p.answers.get(marked.getInt(i)).option);
                list.votes.add(v);
            }
            list.count = list.votes.size();
            addUsers(list.users, account);
            return list;
        }
        if (req instanceof TLRPC.TL_messages_sendVote) {
            if (p.closed) throw failure("POLL_CLOSED");
            if ((p.quiz || p.revoting_disabled) && votes.has(me))
                throw failure("VOTE_ALREADY_ACCEPTED");
            JSONArray selections = new JSONArray();
            for (byte[] b : ((TLRPC.TL_messages_sendVote) req).options) {
                if (b.length != 1 || b[0] < 0 || b[0] >= p.answers.size())
                    throw failure("OPTION_INVALID");
                if (!containsInt(selections, b[0])) selections.put((int) b[0]);
            }
            if (!p.multiple_choice && selections.length() > 1) throw failure("OPTION_INVALID");
            if (selections.length() == 0) votes.remove(me);
            else votes.put(me, selections);
            state.getJSONObject("dates").put(me, now());
            storeData(key, state);
        } else if (req instanceof TLRPC.TL_messages_editMessage) {
            if (!p.creator
                    && !(dialog < 0
                            && chatById(-dialog) != null
                            && isAdmin(chatById(-dialog), selfId())))
                throw failure("CHAT_ADMIN_REQUIRED");
            storeData(key, state.put("closed", true));
        }
        if (!(req instanceof TLRPC.TL_messages_getPollResults)) broadcastPoll(r.mid);
        TLRPC.TL_messageMediaPoll media = pollMedia(r.mid);
        TL_update.TL_updateMessagePoll u = new TL_update.TL_updateMessagePoll();
        u.flags = 3;
        u.peer = peerOf(dialog);
        u.msg_id = id;
        u.poll_id = r.mid;
        u.poll = media.poll;
        u.results = media.results;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        updates.updates.add(u);
        return updates;
    }

    private static void broadcastPoll(long pollId) {
        for (long pid : allProfiles()) {
            int slot = slotOf(pid);
            if (pid == selfId() || slot < 0) continue;
            asProfile(
                    pid,
                    () -> {
                        for (Rec rec : records)
                            if ("poll".equals(rec.mkind) && rec.mid == pollId) {
                                try {
                                    TLRPC.TL_messageMediaPoll media = pollMedia(pollId);
                                    TL_update.TL_updateMessagePoll event =
                                            new TL_update.TL_updateMessagePoll();
                                    event.flags = 3;
                                    event.peer = peerOf(rec.peer);
                                    event.msg_id = rec.id;
                                    event.poll_id = pollId;
                                    event.poll = media.poll;
                                    event.results = media.results;
                                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                                    updates.date = now();
                                    updates.updates.add(event);
                                    Utilities.stageQueue.postRunnable(
                                            () ->
                                                    MessagesController.getInstance(slot)
                                                            .processUpdates(updates, false));
                                } catch (Exception e) {
                                    FileLog.e(e);
                                }
                            }
                        return true;
                    });
        }
    }

    private static void setAudience(Story st, ArrayList<TLRPC.InputPrivacyRule> rules) {
        String key = "audience:" + storyOwner() + ":" + st.id;
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        if (storyOwner() < 0 || rules == null || rules.isEmpty()) {
            world().edit().remove(key).apply();
            return;
        }
        boolean everyone = false;
        for (TLRPC.InputPrivacyRule rule : rules) {
            if (rule instanceof TLRPC.TL_inputPrivacyValueAllowAll
                    || rule instanceof TLRPC.TL_inputPrivacyValueAllowContacts) everyone = true;
            if (rule instanceof TLRPC.TL_inputPrivacyValueAllowUsers)
                for (TLRPC.InputUser u : ((TLRPC.TL_inputPrivacyValueAllowUsers) rule).users)
                    ids.add("" + u.user_id);
        }
        if (everyone) for (long pid : allProfiles()) ids.add("" + pid);
        boolean excluded = false;
        for (TLRPC.InputPrivacyRule rule : rules)
            if (rule instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
                excluded = true;
                for (TLRPC.InputUser u : ((TLRPC.TL_inputPrivacyValueDisallowUsers) rule).users)
                    ids.remove("" + u.user_id);
            }
        if (everyone
                && !excluded
                && rules.size() == 1
                && rules.get(0) instanceof TLRPC.TL_inputPrivacyValueAllowAll)
            world().edit().remove(key).apply();
        else world().edit().putStringSet(key, ids).apply();
    }

    private static boolean mayView(Story st, long viewer) {
        if (storyOwner() == viewer || storyOwner() < 0 && managesStories(storyOwner())) return true;
        java.util.Set<String> allowed =
                world().getStringSet("audience:" + storyOwner() + ":" + st.id, null);
        return (st.pinned || st.expire > now())
                && (allowed == null || allowed.contains("" + viewer));
    }

    private static TLRPC.Reaction reaction(String raw) {
        if (raw.isEmpty()) return null;
        SerializedData in = unpack(raw);
        return TLRPC.Reaction.TLdeserialize(in, in.readInt32(true), true);
    }

    private static void applyReaction(TL_stories.StoryItem item, long owner, long viewer) {
        JSONObject row = data("views:" + owner + ":" + item.id).optJSONObject("" + viewer);
        if (row != null) item.sent_reaction = reaction(row.optString("emoji"));
        if (item.sent_reaction != null) item.flags |= 1 << 15;
    }

    private static TL_stories.TL_storyViews viewStats(long owner, int id) {
        JSONObject views = data("views:" + owner + ":" + id);
        TL_stories.TL_storyViews r = new TL_stories.TL_storyViews();
        r.views_count = views.length();
        r.has_viewers = views.length() > 0;
        r.flags = 16;
        for (java.util.Iterator<String> it = views.keys(); it.hasNext(); ) {
            String pid = it.next();
            if (views.optJSONObject(pid).has("emoji")) r.reactions_count++;
            if (r.recent_viewers.size() < 3) r.recent_viewers.add(Long.parseLong(pid));
        }
        if (!r.recent_viewers.isEmpty()) r.flags |= 1;
        return r;
    }

    private static Story accessibleStory(long pid, int id) {
        long viewer = selfId();
        if (pid < 0) memberChat(-pid, false);
        else if (pid != viewer && !isOtherProfile(pid)) throw failure("PEER_ID_INVALID");
        return inStories(
                pid,
                () -> {
                    for (Story s : stories) if (s.id == id && mayView(s, viewer)) return s;
                    throw failure("STORY_ID_INVALID");
                });
    }

    private static void recordView(long pid, int id, TLRPC.Reaction emoji) throws Exception {
        accessibleStory(pid, id);
        if (pid == selfId()) return;
        String key = "views:" + pid + ":" + id, viewer = "" + selfId();
        JSONObject views = data(key), row = views.optJSONObject(viewer);
        if (row == null) row = new JSONObject().put("date", now());
        if (emoji instanceof TLRPC.TL_reactionEmpty) row.remove("emoji");
        else if (emoji != null) row.put("emoji", packTL(emoji));
        storeData(key, views.put(viewer, row));
    }

    private static TLObject storyActions(int account, TLObject req) throws Exception {
        org.telegram.tgnet.Vector<org.telegram.tgnet.Vector.Int> ids =
                new org.telegram.tgnet.Vector<>(org.telegram.tgnet.Vector.Int::TLDeserialize);
        if (req instanceof TL_stories.TL_stories_readStories) {
            TL_stories.TL_stories_readStories q = (TL_stories.TL_stories_readStories) req;
            String k = "read:" + selfId() + ":" + toId(q.peer);
            world().edit().putInt(k, Math.max(world().getInt(k, 0), q.max_id)).apply();
            return ids;
        }
        if (req instanceof TL_stories.togglePinned
                || req instanceof TL_stories.TL_stories_deleteStories) {
            TL_stories.togglePinned pin =
                    req instanceof TL_stories.togglePinned ? (TL_stories.togglePinned) req : null;
            TL_stories.TL_stories_deleteStories del =
                    pin == null ? (TL_stories.TL_stories_deleteStories) req : null;
            if (toId(pin != null ? pin.peer : del.peer) != storyOwner())
                throw failure("CHAT_ADMIN_REQUIRED");
            for (Story st : stories)
                if ((pin != null ? pin.id : del.id).contains(st.id)) {
                    if (pin != null) st.pinned = pin.pinned;
                    else {
                        stories.remove(st);
                        world().edit()
                                .remove("views:" + storyOwner() + ":" + st.id)
                                .remove("audience:" + storyOwner() + ":" + st.id)
                                .apply();
                    }
                    ids.objects.add(new org.telegram.tgnet.Vector.Int(st.id));
                }
            saveStories();
            return ids;
        }
        if (req instanceof TL_stories.TL_stories_incrementStoryViews) {
            TL_stories.TL_stories_incrementStoryViews q =
                    (TL_stories.TL_stories_incrementStoryViews) req;
            for (int id : q.id) recordView(toId(q.peer), id, null);
            return new TLRPC.TL_boolTrue();
        }
        if (req instanceof TL_stories.TL_stories_getStoriesViews) {
            TL_stories.TL_stories_getStoriesViews q = (TL_stories.TL_stories_getStoriesViews) req;
            TL_stories.TL_stories_storyViews r = new TL_stories.TL_stories_storyViews();
            for (int id : q.id) {
                accessibleStory(toId(q.peer), id);
                r.views.add(viewStats(toId(q.peer), id));
            }
            addUsers(r.users, account);
            return r;
        }
        if (req instanceof TL_stories.TL_stories_getStoryViewsList) {
            TL_stories.TL_stories_getStoryViewsList q =
                    (TL_stories.TL_stories_getStoryViewsList) req;
            if (toId(q.peer) != storyOwner()) throw failure("CHAT_ADMIN_REQUIRED");
            TL_stories.TL_storyViewsList r = new TL_stories.TL_storyViewsList();
            JSONObject views = data("views:" + storyOwner() + ":" + q.id);
            for (java.util.Iterator<String> it = views.keys(); it.hasNext(); ) {
                String pid = it.next();
                JSONObject row = views.getJSONObject(pid);
                TL_stories.TL_storyView v = new TL_stories.TL_storyView();
                v.user_id = Long.parseLong(pid);
                v.date = row.getInt("date");
                v.reaction = reaction(row.optString("emoji"));
                if (v.reaction != null) {
                    v.flags = 4;
                    r.reactions_count++;
                }
                if (q.q == null || plabel(v.user_id).toLowerCase().contains(q.q.toLowerCase()))
                    r.views.add(v);
            }
            java.util.Collections.sort(r.views, (x, y) -> Integer.compare(y.date, x.date));
            r.count = r.views.size();
            r.views_count = views.length();
            addUsers(r.users, account);
            return r;
        }
        long owner;
        Story st;
        if (req instanceof TL_stories.TL_stories_editStory) {
            TL_stories.TL_stories_editStory q = (TL_stories.TL_stories_editStory) req;
            owner = toId(q.peer);
            if (owner != storyOwner()) throw failure("CHAT_ADMIN_REQUIRED");
            st = accessibleStory(owner, q.id);
            if (q.media != null) {
                Rec tmp = mediaRec(selfId(), q.media, q.caption);
                records.remove(tmp);
                save();
                if (tmp.mpath.isEmpty()) throw failure("MEDIA_EMPTY");
                st.mkind = tmp.mkind;
                st.mpath = tmp.mpath;
                st.mmime = tmp.mmime;
                st.mname = tmp.mname;
                st.mx = tmp.mx;
                st.mw = tmp.mw;
                st.mh = tmp.mh;
                st.mid = tmp.mid;
            }
            if ((q.flags & 2) != 0) st.caption = q.caption == null ? "" : q.caption;
            if ((q.flags & 4) != 0) setAudience(st, q.privacy_rules);
            saveStories();
        } else if (req instanceof TL_stories.TL_stories_sendReaction) {
            TL_stories.TL_stories_sendReaction q = (TL_stories.TL_stories_sendReaction) req;
            owner = toId(q.peer);
            st = accessibleStory(owner, q.story_id);
            recordView(owner, q.story_id, q.reaction);
        } else return null;
        TL_stories.TL_updateStory u = new TL_stories.TL_updateStory();
        u.peer = peerOf(owner);
        u.story = inStories(owner, () -> storyItem(st));
        u.story.out = owner == selfId();
        applyReaction(u.story, owner, selfId());
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.date = now();
        updates.updates.add(u);
        addUsers(updates.users, account);
        return updates;
    }
}
