package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.text.TextUtils;
import android.widget.ImageView;
import android.widget.ScrollView;
import org.telegram.messenger.R;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ButterGramOffline;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.utils.tlutils.AmountUtils;
import org.telegram.ui.Stars.StarsIntroActivity;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Offline build: sheet of a collectible username (own: transfer / assign / sell, foreign: buy / offer). */
public class CollectibleUsernameSheet {

    private static final int[][] PALETTE = {
        {0xFFAD646E, 0xFF713E4A},
        {0xFFED745C, 0xFFBC354A},
        {0xFF4DA36B, 0xFF2A7048},
        {0xFF4A90D9, 0xFF2A5FA3},
        {0xFF9C5BD6, 0xFF6A34A0},
        {0xFFE08B3C, 0xFFB4601A},
        {0xFF3DA3A8, 0xFF1F6F74},
        {0xFFD6659A, 0xFFA03A6C},
    };
    private static final String[] PALETTE_NAMES = {"Rose", "Red", "Green", "Blue", "Purple", "Orange", "Teal", "Pink"};

    public static int bgIndex(String name) {
        final int saved = ButterGramOffline.unameBgGet(name);
        if (saved >= 0 && saved < PALETTE.length) return saved;
        return Math.abs(name.toLowerCase(Locale.ROOT).hashCode() % PALETTE.length);
    }

    private static String gram(double g) {
        String s = String.format(Locale.US, "%.2f", g);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    private static TextView text(Context c, String s, int sp, int color, boolean bold) {
        final TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(AndroidUtilities.bold());
        return t;
    }

    private static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_LONG).show();
    }

    // Normalized artwork. Keep the centre clear for the personalized title.
    private static final class Artwork extends FrameLayout {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final Path[] symbols = {
            polygon(-10,-4, -6,-9, 6,-9, 10,-4, 0,8),
            polygon(-10,-6, -5,-1, 0,-9, 5,-1, 10,-6, 8,5, -8,5),
            polygon(-10,1, 10,-8, 6,9, -1,4, 6,-4, -4,3),
            polygon(0,-10, 3,-4, 10,-3, 5,2, 6,9, 0,6, -6,9, -5,2, -10,-3, -3,-4),
            polygon(0,-10, 2,-2, 9,0, 2,2, 0,10, -2,2, -9,0, -2,-2)
        };
        private static final int[][] MARKS = {
            {10,28,2,15},{33,26,1,16},{50,19,0,17},{67,27,2,16},{89,31,3,15},
            {11,73,0,13},{25,83,3,16},{50,91,2,14},{76,82,1,15},{92,72,3,14},
            {21,14,4,5},{42,10,4,7},{59,11,4,5},{79,17,4,7},{25,37,4,4},
            {15,48,4,5},{84,49,4,6},{17,64,4,4},{88,60,4,4},{34,89,4,4},
            {71,39,4,5},{64,88,4,6},{18,26,4,4},{8,57,4,4}
        };
        private final int[] colors;
        private final boolean controls;
        private int field;

        Artwork(Context c, int[] colors, boolean controls) {
            super(c);
            this.colors = colors;
            this.controls = controls;
            setWillNotDraw(false);
        }

        private static Path polygon(int... p) {
            Path path = new Path();
            path.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i+1]);
            path.close();
            return path;
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            super.onSizeChanged(w, h, oldW, oldH);
            field = h - (controls ? dp(76) : 0);
            clip.reset();
            clip.addRoundRect(new android.graphics.RectF(0, 0, w, h + dp(18)), dp(18), dp(18), Path.Direction.CW);
            paint.setShader(new RadialGradient(w * .5f, field * .51f, Math.max(1, w * .55f),
                    colors[0], colors[1], Shader.TileMode.CLAMP));
        }

        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override protected void onDraw(Canvas c) {
            c.save();
            c.clipPath(clip);
            c.drawPaint(paint);
            for (int[] m : MARKS) {
                c.save();
                c.translate(getWidth() * m[0] / 100f, field * m[1] / 100f);
                float scale = dp(m[3]) / 20f;
                c.scale(scale, scale);
                ink.setColor(m[2] == 4 ? 0x58FFFFFF : 0x290F0010);
                c.drawPath(symbols[m[2]], ink);
                if (m[2] == 1) c.drawRect(-8, 6, 8, 8, ink);
                c.restore();
            }
            c.restore();
        }
    }

    private static TextView title(Context c, String name) {
        TextView t = new TextView(c) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                Paint probe = new Paint(getPaint());
                probe.setTextSize(dp(38));
                float fit = width / Math.max(1f, probe.measureText(getText().toString()));
                float size = Math.max(dp(13), Math.min(dp(38), dp(38) * fit));
                if (getTextSize() != size) setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        t.setText("@" + name);
        t.setTextColor(Color.WHITE);
        t.setTypeface(AndroidUtilities.bold());
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(2);
        t.setShadowLayer(dp(4), 0, dp(1), 0x22000000);
        return t;
    }

    private static View divider(Context c) {
        View line = new View(c);
        line.setBackgroundColor(0x28888888);
        return line;
    }

    public static void open(Context context, String rawName, Theme.ResourcesProvider rp) {
        final String name = rawName.replace("@", "");
        final int account = UserConfig.selectedAccount;
        final String[] info = ButterGramOffline.unameInfo(account, name);
        final long owner = Long.parseLong(info[0]);
        final long me = Long.parseLong(info[6]);
        final boolean mine = owner == me;
        final double value = Double.parseDouble(info[3]);
        final long date = Long.parseLong(info[4]);
        final double sale = Double.parseDouble(info[5]);

        final BottomSheet sheet = new BottomSheet(context, false, rp);
        sheet.fixNavigationBarKey(Theme.key_dialogBackground);

        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);

        final int bi = bgIndex(name);
        final FrameLayout header = new Artwork(context, PALETTE[bi], mine);
        final LinearLayout hl = new LinearLayout(context);
        hl.setOrientation(LinearLayout.VERTICAL);
        hl.setGravity(Gravity.CENTER);
        hl.setMinimumHeight(dp(mine ? 198 : 214));
        hl.setPadding(dp(20), dp(42), dp(20), dp(30));
        hl.addView(title(context, name), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        hl.addView(text(context, "Collectible username", 15, 0xCCFFFFFF, false),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 5, 0, 0));
        if (owner != 0) {
            final LinearLayout chip = new LinearLayout(context);
            chip.setGravity(Gravity.CENTER);
            final GradientDrawable cg = new GradientDrawable();
            cg.setColor(0x33000000);
            cg.setCornerRadius(dp(14));
            chip.setBackground(cg);
            chip.setPadding(dp(3), dp(3), dp(10), dp(3));
            final BackupImageView avatar = new BackupImageView(context);
            avatar.setRoundRadius(dp(10));
            final TLRPC.User user = MessagesController.getInstance(account).getUser(owner);
            final AvatarDrawable placeholder = new AvatarDrawable();
            placeholder.setInfo(owner, info[1], null);
            if (user != null) avatar.setForUserOrChat(user, placeholder);
            else avatar.setImageDrawable(placeholder);
            chip.addView(avatar, LayoutHelper.createLinear(20, 20));
            TextView label = text(context, "Assigned to " + info[1], 12, Color.WHITE, true);
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            chip.addView(label, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));
            hl.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 0));
        }
        header.addView(hl, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 0, 0, 0, mine ? 76 : 0));
        final TextView menu = text(context, "\u22EE", 24, Color.WHITE, true);
        menu.setContentDescription("Username background");
        menu.setPadding(dp(14), dp(8), dp(14), dp(8));
        menu.setOnClickListener(v -> {
            final CharSequence[] items = new CharSequence[PALETTE_NAMES.length];
            for (int i = 0; i < items.length; i++) items[i] = PALETTE_NAMES[i];
            new AlertDialog.Builder(context, rp)
                .setTitle("Username background")
                .setItems(items, (d, w) -> {
                    ButterGramOffline.unameBgSet(name, w);
                    sheet.dismiss();
                    open(context, name, rp);
                })
                .show();
        });
        header.addView(menu, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT, 0, 6, 4, 0));
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        if (mine) {
            final LinearLayout actions = new LinearLayout(context);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            final int[] icons = {R.drawable.filled_gift_transfer, R.drawable.filled_new_contact_24,
                    sale > 0 ? R.drawable.filled_gift_sell_off : R.drawable.filled_gift_sell_24};
            final String[] labels = {"Transfer", "Assign to…", sale > 0 ? "Unlist" : "Sell"};
            final Runnable[] acts = new Runnable[3];
            acts[0] = () -> pickProfile(context, rp, account, name, sheet);
            acts[1] = () -> {
                new AlertDialog.Builder(context, rp)
                    .setTitle("Assign @" + name)
                    .setMessage("Make @" + name + " the main username of this profile?")
                    .setPositiveButton("Assign", (d, w) -> {
                        final String err = ButterGramOffline.unameAction(account, "assign", name, "", "");
                        toast(context, err == null ? "@" + name + " assigned" : err);
                        sheet.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            };
            acts[2] = () -> {
                if (sale > 0) {
                    final String err = ButterGramOffline.unameAction(account, "unsell", name, "", "");
                    toast(context, err == null ? "Removed from sale" : err);
                    sheet.dismiss();
                    return;
                }
                final EditText et = new EditText(context);
                et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                et.setHint("Price in GRAM");
                et.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
                final LinearLayout box = new LinearLayout(context);
                box.setPadding(dp(24), dp(8), dp(24), 0);
                box.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                new AlertDialog.Builder(context, rp)
                    .setTitle("Sell @" + name)
                    .setMessage("Buyers pay your price, you receive 98% after the fee.")
                    .setView(box)
                    .setPositiveButton("Sell", (d, w) -> {
                        final String err = ButterGramOffline.unameAction(account, "sell", name, et.getText().toString(), "");
                        toast(context, err == null ? "@" + name + " is listed" : err);
                        sheet.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            };
            for (int i = 0; i < 3; i++) {
                final LinearLayout b = new LinearLayout(context);
                b.setOrientation(LinearLayout.VERTICAL);
                b.setGravity(Gravity.CENTER);
                final GradientDrawable bg = new GradientDrawable();
                bg.setColor(0x26000000);
                bg.setCornerRadius(dp(12));
                b.setBackground(bg);
                ImageView icon = new ImageView(context);
                icon.setImageResource(icons[i]);
                icon.setColorFilter(Color.WHITE);
                b.addView(icon, LayoutHelper.createLinear(24, 24));
                b.addView(text(context, labels[i], 12, Color.WHITE, true), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 4, 0, 0));
                final Runnable act = acts[i];
                b.setOnClickListener(v -> act.run());
                actions.addView(b, LayoutHelper.createLinear(0, 64, 1f, i == 0 ? 12 : 4, 0, i == 2 ? 12 : 4, 0));
            }
            header.addView(actions, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 64, Gravity.BOTTOM, 0, 0, 0, 12));
        }

        final LinearLayout table = new LinearLayout(context);
        table.setOrientation(LinearLayout.VERTICAL);
        final GradientDrawable tg = new GradientDrawable();
        tg.setColor(0x00000000);
        tg.setCornerRadius(dp(12));
        tg.setStroke(dp(1), 0x33888888);
        table.setBackground(tg);
        final int tc = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final String fmt = new SimpleDateFormat("MMMM d, yyyy", Locale.US).format(new Date(date * 1000L));
        final ArrayList<String[]> rows = new ArrayList<>();
        if (owner != 0) rows.add(new String[]{"Owner", info[1]});
        rows.add(new String[]{"Purchased", fmt});
        rows.add(new String[]{"Bought for", gram(value), gram(value * 0.9)});
        if (sale > 0) rows.add(new String[]{"Listed for", gram(sale), gram(sale * 0.9)});
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) table.addView(divider(context), new LinearLayout.LayoutParams(-1, 1));
            String[] data = rows.get(i);
            LinearLayout row = new LinearLayout(context);
            row.setBaselineAligned(false);
            TextView label = text(context, data[0], 14, tc, true);
            label.setPadding(dp(12), dp(11), dp(4), dp(11));
            label.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(label, LayoutHelper.createLinear(104, LayoutHelper.MATCH_PARENT));
            row.addView(divider(context), new LinearLayout.LayoutParams(1, -1));
            TextView cell = text(context, data[1], 14, tc, false);
            cell.setPadding(dp(12), dp(11), dp(10), dp(11));
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setMinHeight(dp(44));
            if (data.length == 3) {
                android.text.SpannableString price = new android.text.SpannableString("♦ " + data[1] + " ≈$" + data[2]);
                android.graphics.drawable.Drawable gem = new android.graphics.drawable.Drawable() {
                    final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
                    final Path shape = Artwork.polygon(0,5, 4,1, 12,1, 16,5, 8,14);
                    final Path light = Artwork.polygon(9,2, 10,5, 13,6, 10,7, 9,10, 8,7, 5,6, 8,5);
                    @Override public void draw(Canvas canvas) {
                        canvas.save();
                        canvas.scale(getBounds().width()/16f, getBounds().height()/16f);
                        brush.setColor(0xFF26A6EF);
                        canvas.drawPath(shape, brush);
                        brush.setColor(Color.WHITE);
                        canvas.drawPath(light, brush);
                        canvas.restore();
                    }
                    @Override public void setAlpha(int alpha) {}
                    @Override public void setColorFilter(android.graphics.ColorFilter filter) { brush.setColorFilter(filter); }
                    @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
                };
                gem.setBounds(0, 0, dp(14), dp(14));
                price.setSpan(new android.text.style.ImageSpan(gem, android.text.style.ImageSpan.ALIGN_BASELINE), 0, 1, 0);
                price.setSpan(new android.text.style.ForegroundColorSpan((tc & 0xFFFFFF) | 0x99000000), price.toString().indexOf('≈'), price.length(), 0);
                cell.setText(price);
            }
            row.addView(cell, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            table.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        root.addView(table, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 16, 14, 16, 0));

        if (!mine && owner != 0) {
            if (sale > 0) {
                final ButtonWithCounterView buy = new ButtonWithCounterView(context, rp).setRound();
                buy.setText("Buy for \u25C6 " + gram(sale), false);
                buy.setOnClickListener(v -> {
                    final String err = ButterGramOffline.unameAction(account, "buy", name, "", "");
                    toast(context, err == null ? "@" + name + " is yours" : err);
                    if (err == null) sheet.dismiss();
                });
                root.addView(buy, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, 14, 16, 0));
            }
            final ButtonWithCounterView offer = new ButtonWithCounterView(context, rp).setRound();
            if (sale > 0) offer.setNeutral();
            offer.setText("Offer to Buy", false);
            offer.setOnClickListener(v -> offerDialog(context, rp, account, name, sheet));
            root.addView(offer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, sale > 0 ? 8 : 14, 16, 0));
        }
        final ButtonWithCounterView copy = new ButtonWithCounterView(context, rp).setRound();
        if (!mine && owner != 0) copy.setNeutral();
        copy.setText("Copy Link", false);
        copy.setOnClickListener(v -> {
            AndroidUtilities.addToClipboard("https://t.me/" + name);
            toast(context, "Link copied");
            sheet.dismiss();
        });
        root.addView(copy, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, (!mine && owner != 0) ? 8 : 14, 16, 16));

        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(root, new FrameLayout.LayoutParams(-1, -2));
        sheet.setCustomView(scroll);
        sheet.show();
    }

    private static void pickProfile(Context context, Theme.ResourcesProvider rp, int account, String name, BottomSheet sheet) {
        final ArrayList<String[]> list = ButterGramOffline.unameProfiles(account);
        if (list.isEmpty()) {
            toast(context, "No other local profiles to transfer to");
            return;
        }
        final CharSequence[] items = new CharSequence[list.size()];
        for (int i = 0; i < items.length; i++) items[i] = list.get(i)[1];
        new AlertDialog.Builder(context, rp)
            .setTitle("Transfer @" + name + " to")
            .setItems(items, (d, w) -> {
                final String err = ButterGramOffline.unameAction(account, "transfer", name, list.get(w)[0], "");
                toast(context, err == null ? "@" + name + " transferred" : err);
                sheet.dismiss();
            })
            .show();
    }

    private static void offerDialog(Context context, Theme.ResourcesProvider rp, int account, String name, BottomSheet sheet) {
        final int[] hours = {48};
        // Adapted from Telegram Android 13.4.6 BalanceCloud.setWalletBalance().
        // Read the same account's local nanoGRAM balance as unameAction("offer").
        final long nanos = Long.parseLong(ButterGramOffline.unameInfo(account, name)[7]);
        final String amount = AmountUtils.Amount.fromNano(nanos, AmountUtils.Currency.TON)
                .round(2).asFormatString(',');
        final TextView balance = text(context, "", 14, Theme.getColor(Theme.key_dialogTextBlack, rp), false);
        balance.setText(StarsIntroActivity.replaceStarsWithPlain(true, "Balance: ⭐️ " + amount, .85f));
        balance.setContentDescription("Balance: " + amount + " GRAM");
        balance.setPadding(dp(14), dp(7), dp(12), dp(7));
        balance.setBackground(Theme.createRoundRectDrawable(dp(18), Theme.getColor(Theme.key_dialogBackground, rp)));
        balance.setElevation(dp(2));
        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        final int tc = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final EditText et = new EditText(context);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        box.addView(balance, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));
        et.setHint("GRAM to offer");
        et.setTextColor(tc);
        box.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final TextView recv = text(context, "The owner will receive 0 Grams.", 13, 0xFF888888, false);
        box.addView(recv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 0, 6, 0, 0));
        final TextView dur = text(context, "Offer Duration: 48 Hours (tap to change)", 15, 0xFF3390EC, false);
        dur.setPadding(0, dp(14), 0, dp(6));
        dur.setOnClickListener(v -> {
            hours[0] = hours[0] == 48 ? 72 : hours[0] == 72 ? 24 : 48;
            dur.setText("Offer Duration: " + hours[0] + " Hours (tap to change)");
        });
        box.addView(dur, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                double g = 0;
                try {
                    g = Double.parseDouble(s.toString().replace(',', '.'));
                } catch (Exception ignore) {
                }
                recv.setText("The owner will receive " + gram(g * 0.98) + " Grams.");
            }
        });
        new AlertDialog.Builder(context, rp)
            .setTitle("Offer to Buy @" + name)
            .setView(box)
            .setPositiveButton("Offer", (d, w) -> {
                final String err = ButterGramOffline.unameAction(account, "offer", name, et.getText().toString(), String.valueOf(hours[0]));
                toast(context, err == null ? "Offer sent. Grams are held until the owner answers." : err);
                if (err == null) sheet.dismiss();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }
}
