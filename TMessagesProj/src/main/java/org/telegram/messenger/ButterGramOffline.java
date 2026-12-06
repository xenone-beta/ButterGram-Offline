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
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.Stars.StarsController;

import java.io.File;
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
    private static final String PREFS = "buttergram_offline";

    private static final Random random = new Random();

    private static final class Rec {
        int id;
        int date;
        boolean out;
        String text;
    }

    private static final ArrayList<Rec> records = new ArrayList<>();
    private static boolean loaded;

    // ---------------------------------------------------------------- persistence

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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
                records.add(r);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static synchronized void save() {
        try {
            final JSONArray arr = new JSONArray();
            final int from = Math.max(0, records.size() - 300);
            for (int i = from; i < records.size(); i++) {
                final Rec r = records.get(i);
                final JSONObject o = new JSONObject();
                o.put("id", r.id);
                o.put("date", r.date);
                o.put("out", r.out);
                o.put("text", r.text);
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
        return prefs().getLong("self_id", 1000000001L);
    }

    private static TLRPC.TL_peerUser peer(long id) {
        final TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = id;
        return p;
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
    }

    private static TLRPC.TL_user bot() {
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = BOT_ID;
        u.access_hash = 1;
        u.first_name = "ButterBot";
        u.username = "ButterBot";
        u.bot = true;
        u.bot_nochats = true;
        u.bot_info_version = 1;
        u.verified = true;
        u.contact = true;
        final TLRPC.TL_userStatusOnline st = new TLRPC.TL_userStatusOnline();
        st.expires = now() + 3600;
        u.status = st;
        fixFlags(u);
        return u;
    }

    private static TLRPC.TL_user self(int account) {
        final TLRPC.User cur = UserConfig.getInstance(account).getCurrentUser();
        if (cur instanceof TLRPC.TL_user && cur.id == selfId()) {
            final TLRPC.TL_user u = (TLRPC.TL_user) cur;
            fixFlags(u);
            return u;
        }
        final TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = selfId();
        u.access_hash = 1;
        u.self = true;
        u.first_name = prefs().getString("name", "ButterGram");
        u.phone = prefs().getString("phone", "70000000000");
        u.verified = prefs().getBoolean("verified", false);
        u.premium = prefs().getBoolean("premium", false);
        u.scam = prefs().getBoolean("scam", false);
        u.fake = prefs().getBoolean("fake", false);
        final TLRPC.TL_userStatusOnline st = new TLRPC.TL_userStatusOnline();
        st.expires = now() + 3600;
        u.status = st;
        fixFlags(u);
        return u;
    }

    // ---------------------------------------------------------------- messages

    private static TLRPC.TL_message build(Rec r, boolean unread) {
        final TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = r.id;
        m.date = r.date;
        m.message = r.text;
        m.out = r.out;
        m.unread = unread;
        m.flags = 256 | (r.out ? 2 : 0);
        m.from_id = peer(r.out ? selfId() : BOT_ID);
        m.peer_id = peer(r.out ? BOT_ID : selfId());
        m.dialog_id = BOT_ID;
        return m;
    }

    private static synchronized Rec add(boolean out, String text) {
        load();
        final Rec r = new Rec();
        r.id = nextId();
        r.date = now();
        r.out = out;
        r.text = text;
        records.add(r);
        save();
        return r;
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

    private static TLRPC.TL_dialog dialog() {
        load();
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.peer = peer(BOT_ID);
        d.top_message = records.isEmpty() ? 0 : records.get(records.size() - 1).id;
        d.unread_count = 0;
        d.read_inbox_max_id = d.top_message;
        d.read_outbox_max_id = d.top_message;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.pts = 1;
        return d;
    }

    private static void deliver(int account, Rec r, boolean unread) {
        final TL_update.TL_updateNewMessage un = new TL_update.TL_updateNewMessage();
        un.message = build(r, unread);
        un.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
        un.pts_count = 1;
        final TLRPC.TL_updates upd = new TLRPC.TL_updates();
        upd.updates.add(un);
        upd.users.add(bot());
        upd.users.add(self(account));
        upd.date = now();
        upd.seq = 0;
        MessagesController.getInstance(account).processUpdates(upd, false);
    }

    private static void botSay(int account, String text) {
        Utilities.stageQueue.postRunnable(() -> {
            final Rec r = add(false, text);
            deliver(account, r, true);
        }, 600);
    }

    // ---------------------------------------------------------------- request handling

    private static TLRPC.TL_error error(String text) {
        final TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = 400;
        e.text = text;
        return e;
    }

    /** @return true when the request was answered here (always, in offline mode). */
    public static boolean intercept(int account, TLObject req, RequestDelegate cb, RequestDelegateTimestamp cbt) {
        TLObject res = null;
        TLRPC.TL_error err = null;
        try {
            res = answer(account, req);
        } catch (IllegalStateException t) {
            final String m = t.getMessage();
            err = error(m != null && m.startsWith("ERR:") ? m.substring(4) : "OFFLINE_MODE");
        } catch (Throwable t) {
            FileLog.e(t);
        }
        if (res == null && err == null) {
            err = error("OFFLINE_MODE");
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
        return p instanceof TLRPC.TL_inputPeerSelf || (p instanceof TLRPC.TL_inputPeerUser && p.user_id == selfId());
    }

    private static TLObject answer(int account, TLObject req) {
        load();
        final String name = req.getClass().getSimpleName();

        if (req instanceof TLRPC.TL_auth_sendCode) {
            final String phone = ((TLRPC.TL_auth_sendCode) req).phone_number;
            final String digits = phone == null ? "" : phone.replaceAll("[^0-9]", "");
            long id = 1000000000L + (digits.hashCode() & 0x7fffffffL) % 90000000L;
            prefs().edit().putString("phone", digits).putLong("self_id", id).apply();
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
            final TLRPC.TL_auth_authorization a = new TLRPC.TL_auth_authorization();
            a.user = self(account);
            return a;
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
                r.dialogs.add(dialog());
                if (!records.isEmpty()) {
                    r.messages.add(build(records.get(records.size() - 1), false));
                }
                r.users.add(bot());
                r.users.add(self(account));
            }
            r.count = r.dialogs.size();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getPeerDialogs) {
            final TLRPC.TL_messages_peerDialogs r = new TLRPC.TL_messages_peerDialogs();
            r.dialogs.add(dialog());
            if (!records.isEmpty()) {
                r.messages.add(build(records.get(records.size() - 1), false));
            }
            r.users.add(bot());
            r.users.add(self(account));
            r.state = state();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_getHistory) {
            final TLRPC.TL_messages_getHistory q = (TLRPC.TL_messages_getHistory) req;
            final TLRPC.TL_messages_messages r = new TLRPC.TL_messages_messages();
            final int limit = q.limit <= 0 ? 20 : q.limit;
            for (int i = records.size() - 1; i >= 0 && r.messages.size() < limit; i--) {
                final Rec rec = records.get(i);
                if (q.offset_id != 0 && rec.id >= q.offset_id) {
                    continue;
                }
                r.messages.add(build(rec, false));
            }
            r.users.add(bot());
            r.users.add(self(account));
            r.count = records.size();
            return r;
        }
        if (req instanceof TLRPC.TL_messages_sendMessage) {
            final TLRPC.TL_messages_sendMessage q = (TLRPC.TL_messages_sendMessage) req;
            final Rec mine = add(true, q.message == null ? "" : q.message);
            final TLRPC.TL_updateShortSentMessage r = new TLRPC.TL_updateShortSentMessage();
            r.out = true;
            r.flags = 2;
            r.id = mine.id;
            r.pts = MessagesStorage.getInstance(account).getLastPtsValue() + 1;
            r.pts_count = 1;
            r.date = mine.date;
            handleCommand(account, mine.text);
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
                } else if (iu instanceof TLRPC.TL_inputUser && iu.user_id == BOT_ID) {
                    v.objects.add(bot());
                }
            }
            return v;
        }
        if (req instanceof TLRPC.TL_users_getFullUser) {
            final TLRPC.InputUser iu = ((TLRPC.TL_users_getFullUser) req).id;
            final boolean isBot = iu instanceof TLRPC.TL_inputUser && iu.user_id == BOT_ID;
            final TLRPC.TL_users_userFull r = new TLRPC.TL_users_userFull();
            final TLRPC.TL_userFull f = new TLRPC.TL_userFull();
            final TLRPC.User u = isBot ? bot() : self(account);
            f.id = u.id;
            f.user = u;
            f.about = isBot ? "Локальный бот ButterGram: /help" : "";
            f.notify_settings = new TLRPC.TL_peerNotifySettings();
            f.settings = new TLRPC.TL_peerSettings();
            f.stargifts_count = isBot ? 0 : gifts.size();
            r.full_user = f;
            r.users.add(u);
            return r;
        }
        if (req instanceof TLRPC.TL_contacts_getContacts) {
            final TLRPC.TL_contacts_contacts r = new TLRPC.TL_contacts_contacts();
            final TLRPC.TL_contact c = new TLRPC.TL_contact();
            c.user_id = BOT_ID;
            r.contacts.add(c);
            r.users.add(bot());
            return r;
        }
        if (req instanceof TL_stars.getSavedStarGifts) {
            final TL_stars.TL_payments_savedStarGifts r = new TL_stars.TL_payments_savedStarGifts();
            if (isSelfPeer(((TL_stars.getSavedStarGifts) req).peer)) {
                r.gifts.addAll(gifts);
            }
            r.count = r.gifts.size();
            r.users.add(self(account));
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
            case "getStarsStatus":
                return new TLRPC.TL_boolTrue();
        }
        return null;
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
            "Команды ButterBot:\n"
                    + "/verify — галочка верификации вкл/выкл\n"
                    + "/premium — премиум вкл/выкл\n"
                    + "/scam — метка «scam» вкл/выкл\n"
                    + "/fake — метка «fake» вкл/выкл\n"
                    + "/name Имя — сменить имя\n"
                    + "/gift [название] — выдать уникальный подарок (/gifts — список)\n"
                    + "/gifts — список подарков\n"
                    + "/clear — убрать все подарки";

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
        final SharedPreferences.Editor ed = prefs().edit();
        switch (cmd) {
            case "/start":
            case "/help":
                botSay(account, HELP);
                break;
            case "/verify":
            case "/premium":
            case "/scam":
            case "/fake": {
                final String key = cmd.substring(1);
                final boolean v = !prefs().getBoolean(key, false);
                ed.putBoolean(key, v).apply();
                final TLRPC.TL_user u = self(account);
                if (key.equals("verify")) {
                    prefs().edit().putBoolean("verified", v).apply();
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
                    botSay(account, "Использование: /name Имя");
                } else {
                    ed.putString("name", arg).apply();
                    self(account).first_name = arg;
                    applySelf(account);
                    botSay(account, "Имя изменено");
                }
                break;
            }
            case "/gifts": {
                final StringBuilder sb = new StringBuilder("Подарки:");
                for (Catalog c : CATALOG) {
                    sb.append("\n").append(c.glyph).append(" ").append(c.key);
                }
                sb.append("\n\nПример: /gift bear");
                botSay(account, sb.toString());
                break;
            }
            case "/gift": {
                Catalog pick = null;
                for (Catalog c : CATALOG) {
                    if (arg.isEmpty() ? false : c.key.equalsIgnoreCase(arg)) {
                        pick = c;
                    }
                }
                if (pick == null) {
                    pick = CATALOG[random.nextInt(CATALOG.length)];
                }
                giveGift(account, pick);
                botSay(account, "Выдан подарок " + pick.glyph + " " + pick.title + " #" + gifts.size() + ". Закреплён в профиле.");
                break;
            }
            case "/clear":
                gifts.clear();
                refreshGifts(account);
                botSay(account, "Подарки удалены");
                break;
            default:
                botSay(account, "Неизвестная команда. /help");
        }
    }

    // ---------------------------------------------------------------- gifts

    private static final class Catalog {
        final String key, glyph, title;
        final int center, edge, pattern;

        Catalog(String key, String glyph, String title, int center, int edge, int pattern) {
            this.key = key;
            this.glyph = glyph;
            this.title = title;
            this.center = center;
            this.edge = edge;
            this.pattern = pattern;
        }
    }

    private static final Catalog[] CATALOG = {
            new Catalog("bear", "🧸", "Plush Bear", 0xFFE8B16B, 0xFFB5702E, 0xFFFFE2B0),
            new Catalog("rose", "🌹", "Red Rose", 0xFFFF6B81, 0xFFB3203A, 0xFFFFC2CC),
            new Catalog("cake", "🎂", "Sweet Cake", 0xFFFFA8D5, 0xFFC4488F, 0xFFFFE0F1),
            new Catalog("rocket", "🚀", "Rocket", 0xFF6EC1FF, 0xFF2A6FB8, 0xFFCDEBFF),
            new Catalog("diamond", "💎", "Diamond", 0xFF56E0D2, 0xFF138A86, 0xFFC6FFF8),
            new Catalog("frog", "🐸", "Pepe", 0xFF8DDB6E, 0xFF3C8A28, 0xFFE0FFD0),
            new Catalog("crown", "👑", "Crown", 0xFFFFD45E, 0xFFB38612, 0xFFFFF1BF),
            new Catalog("ghost", "👻", "Ghost", 0xFFB59CFF, 0xFF5A3FB8, 0xFFE6DCFF),
    };

    private static final ArrayList<TL_stars.SavedStarGift> gifts = new ArrayList<>();

    private static TLRPC.TL_document makeDoc(int account, String glyph, boolean sparkle) {
        final TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = 5000000000000L + random.nextInt(1000000000);
        d.access_hash = 1;
        d.file_reference = new byte[0];
        d.date = now();
        d.mime_type = "image/png";
        d.dc_id = 2;
        final TLRPC.TL_documentAttributeFilename fn = new TLRPC.TL_documentAttributeFilename();
        fn.file_name = "gift" + d.id + ".png";
        d.attributes.add(fn);
        final TLRPC.TL_documentAttributeImageSize sz = new TLRPC.TL_documentAttributeImageSize();
        sz.w = 256;
        sz.h = 256;
        d.attributes.add(sz);
        final TLRPC.TL_documentAttributeCustomEmoji ce = new TLRPC.TL_documentAttributeCustomEmoji();
        ce.alt = glyph;
        ce.stickerset = new TLRPC.TL_inputStickerSetEmpty();
        ce.free = true;
        ce.text_color = sparkle;
        d.attributes.add(ce);
        try {
            final Bitmap bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(bmp);
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(sparkle ? 170 : 200);
            p.setColor(0xFFFFFFFF);
            final Paint.FontMetrics fm = p.getFontMetrics();
            c.drawText(sparkle ? "✦" : glyph, 128, 128 - (fm.ascent + fm.descent) / 2f, p);
            final File f = FileLoader.getInstance(account).getPathToAttach(d, true);
            f.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            d.size = f.length();
            bmp.recycle();
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return d;
    }

    private static void giveGift(int account, Catalog c) {
        final TL_stars.TL_starGiftUnique g = new TL_stars.TL_starGiftUnique();
        g.id = 6000000000000L + random.nextInt(1000000000);
        g.gift_id = g.id;
        g.title = c.title;
        g.num = gifts.size() + 1;
        g.slug = c.title.replace(" ", "") + "-" + g.num;
        g.owner_id = peer(selfId());
        g.availability_issued = g.num;
        g.availability_total = 100000;

        final TL_stars.starGiftAttributeModel model = new TL_stars.starGiftAttributeModel();
        model.name = c.title;
        model.document = makeDoc(account, c.glyph, false);
        g.attributes.add(model);

        final TL_stars.starGiftAttributePattern pat = new TL_stars.starGiftAttributePattern();
        pat.name = "Sparkles";
        pat.document = makeDoc(account, c.glyph, true);
        g.attributes.add(pat);

        final TL_stars.starGiftAttributeBackdrop bd = new TL_stars.starGiftAttributeBackdrop();
        bd.name = "Backdrop";
        bd.backdrop_id = random.nextInt(1000);
        bd.center_color = c.center & 0xFFFFFF;
        bd.edge_color = c.edge & 0xFFFFFF;
        bd.pattern_color = c.pattern & 0xFFFFFF;
        bd.text_color = 0xFFFFFF;
        g.attributes.add(bd);

        final TL_stars.TL_savedStarGift s = new TL_stars.TL_savedStarGift();
        s.gift = g;
        s.date = now();
        s.saved_id = g.id;
        s.pinned_to_top = true;
        s.gift_num = g.num;
        s.from_id = peer(BOT_ID);
        gifts.add(s);
        refreshGifts(account);
    }

    private static void refreshGifts(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                StarsController.getInstance(account).invalidateProfileGifts(selfId());
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }
}
